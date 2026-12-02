package com.noop.stability

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.work.WorkManager
import com.noop.push.SelfHostedPushScheduler
import com.noop.ui.CoachBriefScheduler
import com.noop.widget.StressWidgetReceiver

/**
 * Pure, testable runtime scheduling policy for Goose (Item #24, Part 2).
 *
 * Keeps donor Forge/cloud classes intact and compilable while preventing Goose from arming
 * quarantined/retired schedulers (`SelfHostedPushScheduler`, `CoachBriefScheduler`,
 * `CoachReminders`, `CoreExerciseMedia`) and gating `StressWidgetRefresh` strictly on whether
 * the user actually has a home-screen stress widget pinned.
 */
object GooseSchedulerPolicy {

    enum class SchedulerId {
        GOOSE_MAINTENANCE,
        STALE_BATTERY,
        STRESS_WIDGET_REFRESH,
        SELF_HOSTED_PUSH,
        COACH_BRIEF,
        COACH_REMINDERS,
        CORE_EXERCISE_MEDIA,
    }

    enum class Directive {
        SCHEDULE,
        SKIP,
        CANCEL,
    }

    private const val COACH_CHECKIN_WORK = "noop_coach_checkin_daily"
    private const val COACH_PLAN_TAG = "noop_coach_plan_reminder"
    private const val EXERCISE_MEDIA_WORK = "noop.installExerciseMedia"

    fun isQuarantinedInGoose(scheduler: SchedulerId): Boolean = when (scheduler) {
        SchedulerId.SELF_HOSTED_PUSH,
        SchedulerId.COACH_BRIEF,
        SchedulerId.COACH_REMINDERS,
        SchedulerId.CORE_EXERCISE_MEDIA,
        -> true
        SchedulerId.GOOSE_MAINTENANCE,
        SchedulerId.STALE_BATTERY,
        SchedulerId.STRESS_WIDGET_REFRESH,
        -> false
    }

    /** Pure pinned-widget gate: schedule periodic stress widget refresh ONLY when >= 1 widget is pinned. */
    fun shouldScheduleStressWidgetRefresh(pinnedWidgetCount: Int): Boolean = pinnedWidgetCount > 0

    /**
     * Pure scheduling decision for every startup/background job.
     *
     * - Quarantined schedulers are always `CANCEL` in Goose UI mode (suppressing & cleaning up stray jobs),
     *   `SKIP` in Safe Mode, and `SCHEDULE` only when running legacy Forge mode outside Safe Mode.
     * - `STRESS_WIDGET_REFRESH` is `SKIP` in Safe Mode, `SCHEDULE` when `pinnedWidgetCount > 0`,
     *   and `CANCEL` when `pinnedWidgetCount == 0`.
     * - `GOOSE_MAINTENANCE` and `STALE_BATTERY` are `SKIP` in Safe Mode and `SCHEDULE` otherwise.
     */
    fun decide(
        scheduler: SchedulerId,
        gooseUiEnabled: Boolean,
        safeMode: Boolean,
        pinnedWidgetCount: Int = 0,
    ): Directive = when (scheduler) {
        SchedulerId.SELF_HOSTED_PUSH,
        SchedulerId.COACH_BRIEF,
        SchedulerId.COACH_REMINDERS,
        SchedulerId.CORE_EXERCISE_MEDIA,
        -> when {
            gooseUiEnabled -> Directive.CANCEL
            safeMode -> Directive.SKIP
            else -> Directive.SCHEDULE
        }

        SchedulerId.STRESS_WIDGET_REFRESH -> when {
            safeMode -> Directive.SKIP
            shouldScheduleStressWidgetRefresh(pinnedWidgetCount) -> Directive.SCHEDULE
            else -> Directive.CANCEL
        }

        SchedulerId.GOOSE_MAINTENANCE,
        SchedulerId.STALE_BATTERY,
        -> if (safeMode) Directive.SKIP else Directive.SCHEDULE
    }

    /** Count currently pinned stress widgets via Android's [AppWidgetManager]. Fails closed to 0. */
    fun countPinnedStressWidgets(context: Context): Int = runCatching {
        val app = context.applicationContext
        val mgr = AppWidgetManager.getInstance(app) ?: return@runCatching 0
        mgr.getAppWidgetIds(ComponentName(app, StressWidgetReceiver::class.java)).size
    }.getOrDefault(0)

    /** Cancel any stray queued WorkManager jobs for quarantined/retired Forge/cloud schedulers. */
    fun silenceQuarantinedSchedulers(context: Context) {
        val app = context.applicationContext
        runCatching {
            val wm = WorkManager.getInstance(app)
            wm.cancelUniqueWork(SelfHostedPushScheduler.UNIQUE_WORK)
            wm.cancelUniqueWork(COACH_CHECKIN_WORK)
            wm.cancelAllWorkByTag(COACH_PLAN_TAG)
            wm.cancelUniqueWork(EXERCISE_MEDIA_WORK)
        }
        runCatching { CoachBriefScheduler.cancel(app) }
    }
}
