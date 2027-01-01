package com.noop.stability

import android.app.job.JobScheduler
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import com.noop.core.runCatchingCancellable
import com.noop.notif.StaleBatteryWorker
import com.noop.push.SelfHostedPushScheduler
import com.noop.widget.StressWidgetReceiver
import com.noop.widget.StressWidgetRefresh
import java.util.concurrent.TimeUnit

/**
 * Pure, testable runtime scheduling policy for Goose (Item #24, Part 2).
 *
 * Keeps quarantined schedulers cancelled (`SelfHostedPushScheduler` and legacy WorkManager tags)
 * and gates `StressWidgetRefresh` strictly on whether the user actually has a home-screen stress widget pinned.
 */
object GooseSchedulerPolicy {

    enum class SchedulerId {
        GOOSE_MAINTENANCE,
        STALE_BATTERY,
        STRESS_WIDGET_REFRESH,
        SELF_HOSTED_PUSH,
    }

    enum class Directive {
        SCHEDULE,
        SKIP,
        CANCEL,
    }

    private const val COACH_CHECKIN_WORK = "noop_coach_checkin_daily"
    private const val COACH_PLAN_TAG = "noop_coach_plan_reminder"
    private const val EXERCISE_MEDIA_WORK = "noop.installExerciseMedia"
    private const val COACH_BRIEF_WORK = "noop_coach_brief_daily"
    internal const val SYSTEM_JOB_SERVICE_CLASS = "androidx.work.impl.background.systemjob.SystemJobService"
    internal const val EXTRA_WORK_SPEC_ID = "EXTRA_WORK_SPEC_ID"

    internal data class PeriodicWorkStatus(
        val id: String,
        val state: WorkInfo.State,
    )

    fun isQuarantinedInGoose(scheduler: SchedulerId): Boolean = when (scheduler) {
        SchedulerId.SELF_HOSTED_PUSH -> true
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
     * - `SELF_HOSTED_PUSH` is always `CANCEL` in Goose (suppressing & cleaning up stray jobs).
     * - `STRESS_WIDGET_REFRESH` is `SKIP` in Safe Mode, `SCHEDULE` when `pinnedWidgetCount > 0`,
     *   and `CANCEL` when `pinnedWidgetCount == 0`.
     * - `GOOSE_MAINTENANCE` and `STALE_BATTERY` are `SKIP` in Safe Mode and `SCHEDULE` otherwise.
     */
    fun decide(
        scheduler: SchedulerId,
        safeMode: Boolean,
        pinnedWidgetCount: Int = 0,
    ): Directive = when (scheduler) {
        SchedulerId.SELF_HOSTED_PUSH -> Directive.CANCEL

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
            val wm = WorkManagerAccess.orNull(app, "quarantined schedulers") ?: return
            wm.cancelUniqueWork(SelfHostedPushScheduler.UNIQUE_WORK)
            wm.cancelUniqueWork(COACH_CHECKIN_WORK)
            wm.cancelAllWorkByTag(COACH_PLAN_TAG)
            wm.cancelUniqueWork(EXERCISE_MEDIA_WORK)
            wm.cancelUniqueWork(COACH_BRIEF_WORK)
        }
    }

    /** Expected periodic workers enabled under the current [safeMode] and widget count. */
    internal fun expectedPeriodicSchedules(
        safeMode: Boolean,
        pinnedStressWidgets: Int,
    ): List<Pair<String, () -> PeriodicWorkRequest>> = buildList {
        if (decide(SchedulerId.STALE_BATTERY, safeMode) == Directive.SCHEDULE) {
            add(StaleBatteryWorker.WORK to StaleBatteryWorker::periodicRequest)
        }
        if (decide(SchedulerId.GOOSE_MAINTENANCE, safeMode) == Directive.SCHEDULE) {
            add(GooseMaintenanceWorker.WORK_NAME to GooseMaintenanceWorker::periodicRequest)
        }
        if (decide(SchedulerId.STRESS_WIDGET_REFRESH, safeMode, pinnedStressWidgets) == Directive.SCHEDULE) {
            add(StressWidgetRefresh.WORK to StressWidgetRefresh::periodicRequest)
        }
    }

    /** Pending `SystemJobService` work-spec UUIDs currently held by Android's [JobScheduler], or null if unavailable. */
    internal fun pendingSystemJobWorkSpecIds(app: Context, jobScheduler: JobScheduler): Set<String>? =
        runCatching {
            val systemJobComponent = ComponentName(app, SYSTEM_JOB_SERVICE_CLASS)
            buildSet {
                for (job in jobScheduler.allPendingJobs) {
                    if (job.service != systemJobComponent) continue
                    val workSpecId = job.extras?.getString(EXTRA_WORK_SPEC_ID)
                    if (!workSpecId.isNullOrBlank()) add(workSpecId)
                }
            }
        }.getOrNull()

    /**
     * Repairs periodic workers whose WorkManager DB row is `ENQUEUED` (e.g. orphaned by a cold-start
     * `onExecuted`/`reschedule` race or interrupted full-disk launch) yet has no pending `SystemJobService`
     * entry in [JobScheduler]. `UPDATE` preserves `lastEnqueueTime` and `periodCount` while resetting
     * `schedule_requested_at = -1` and calling `Schedulers.schedule`.
     */
    internal fun reconcilePeriodicJobs(
        context: Context,
        safeMode: Boolean,
        pinnedStressWidgets: Int = countPinnedStressWidgets(context),
    ): Boolean {
        val app = context.applicationContext
        val expected = expectedPeriodicSchedules(safeMode, pinnedStressWidgets)
        if (expected.isEmpty()) return false
        val wm = WorkManagerAccess.orNull(app, "periodic job reconcile") ?: return false
        val jobScheduler = app.getSystemService(JobScheduler::class.java) ?: return false
        return reconcilePeriodicJobs(
            expected = expected,
            pendingJobWorkIds = { pendingSystemJobWorkSpecIds(app, jobScheduler) },
            queryWorkInfos = { name ->
                runCatchingCancellable {
                    wm.getWorkInfosForUniqueWork(name).get(2, TimeUnit.SECONDS)
                        .map { PeriodicWorkStatus(it.id.toString(), it.state) }
                }.getOrNull()
            },
            enqueue = { name, policy, request ->
                runCatchingCancellable {
                    wm.enqueueUniquePeriodicWork(name, policy, request).result.get(2, TimeUnit.SECONDS)
                }.isSuccess
            },
        )
    }

    internal fun reconcilePeriodicJobs(
        expected: List<Pair<String, () -> PeriodicWorkRequest>>,
        pendingJobWorkIds: () -> Set<String>?,
        queryWorkInfos: (String) -> List<PeriodicWorkStatus>?,
        enqueue: (String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest) -> Boolean,
    ): Boolean {
        if (expected.isEmpty()) return false
        val pendingIds = pendingJobWorkIds() ?: return false
        var needsFollowUp = false
        for ((workName, buildRequest) in expected) {
            val infos = queryWorkInfos(workName) ?: continue
            if (infos.any { it.state == WorkInfo.State.RUNNING }) {
                needsFollowUp = true
                continue
            }
            val enqueued = infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED }
            when {
                enqueued == null -> {
                    if (enqueue(workName, ExistingPeriodicWorkPolicy.KEEP, buildRequest())) {
                        needsFollowUp = true
                    }
                }
                enqueued.id !in pendingIds -> {
                    if (enqueue(workName, ExistingPeriodicWorkPolicy.UPDATE, buildRequest())) {
                        needsFollowUp = true
                    }
                }
            }
        }
        return needsFollowUp
    }
}
