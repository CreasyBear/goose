package com.noop.stability

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.WorkInfo
import com.noop.notif.StaleBatteryWorker
import com.noop.stability.GooseSchedulerPolicy.Directive
import com.noop.stability.GooseSchedulerPolicy.PeriodicWorkStatus
import com.noop.stability.GooseSchedulerPolicy.SchedulerId
import com.noop.widget.StressWidgetRefresh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GooseSchedulerPolicyTest {

    @Test
    fun `quarantined cloud schedulers are cancelled in Goose`() {
        assertTrue(GooseSchedulerPolicy.isQuarantinedInGoose(SchedulerId.SELF_HOSTED_PUSH))
        assertEquals(
            "Goose must cancel SELF_HOSTED_PUSH",
            Directive.CANCEL,
            GooseSchedulerPolicy.decide(SchedulerId.SELF_HOSTED_PUSH, safeMode = false),
        )
    }

    @Test
    fun `StressWidgetRefresh is skipped when no widget is pinned and scheduled when pinned`() {
        assertFalse(GooseSchedulerPolicy.shouldScheduleStressWidgetRefresh(0))
        assertFalse(GooseSchedulerPolicy.shouldScheduleStressWidgetRefresh(-1))
        assertTrue(GooseSchedulerPolicy.shouldScheduleStressWidgetRefresh(1))
        assertTrue(GooseSchedulerPolicy.shouldScheduleStressWidgetRefresh(3))

        assertFalse(StressWidgetRefresh.shouldScheduleStressWidgetRefresh(0))
        assertTrue(StressWidgetRefresh.shouldScheduleStressWidgetRefresh(1))

        assertEquals(
            Directive.CANCEL,
            GooseSchedulerPolicy.decide(
                SchedulerId.STRESS_WIDGET_REFRESH,
                safeMode = false,
                pinnedWidgetCount = 0,
            ),
        )
        assertEquals(
            Directive.SCHEDULE,
            GooseSchedulerPolicy.decide(
                SchedulerId.STRESS_WIDGET_REFRESH,
                safeMode = false,
                pinnedWidgetCount = 2,
            ),
        )
    }

    @Test
    fun `Safe Mode suppresses optional background schedulers`() {
        assertEquals(
            Directive.SKIP,
            GooseSchedulerPolicy.decide(SchedulerId.GOOSE_MAINTENANCE, safeMode = true),
        )
        assertEquals(
            Directive.SKIP,
            GooseSchedulerPolicy.decide(SchedulerId.STALE_BATTERY, safeMode = true),
        )
        assertEquals(
            Directive.SKIP,
            GooseSchedulerPolicy.decide(
                SchedulerId.STRESS_WIDGET_REFRESH,
                safeMode = true,
                pinnedWidgetCount = 2,
            ),
        )
    }

    @Test
    fun `daily maintenance and stale battery are scheduled normally outside Safe Mode`() {
        assertEquals(
            Directive.SCHEDULE,
            GooseSchedulerPolicy.decide(SchedulerId.GOOSE_MAINTENANCE, safeMode = false),
        )
        assertEquals(
            Directive.SCHEDULE,
            GooseSchedulerPolicy.decide(SchedulerId.STALE_BATTERY, safeMode = false),
        )
    }

    @Test
    fun `reconcilePeriodicJobs repairs orphaned ENQUEUED work missing from JobScheduler via UPDATE`() {
        val expected = GooseSchedulerPolicy.expectedPeriodicSchedules(safeMode = false, pinnedStressWidgets = 0)
        assertEquals(listOf(StaleBatteryWorker.WORK, GooseMaintenanceWorker.WORK_NAME), expected.map { it.first })

        val calls = mutableListOf<Pair<String, ExistingPeriodicWorkPolicy>>()
        val followUp = GooseSchedulerPolicy.reconcilePeriodicJobs(
            expected = expected,
            // WorkManager DB thinks both periodic workers are ENQUEUED, but JobScheduler has 0 pending jobs
            // (post-full-disk launch + cold-start onExecuted/reschedule race state).
            pendingJobWorkIds = { emptySet() },
            queryWorkInfos = { name ->
                when (name) {
                    StaleBatteryWorker.WORK -> listOf(PeriodicWorkStatus("uuid-battery", WorkInfo.State.ENQUEUED))
                    GooseMaintenanceWorker.WORK_NAME -> listOf(PeriodicWorkStatus("uuid-maint", WorkInfo.State.ENQUEUED))
                    else -> emptyList()
                }
            },
            enqueue = { name, policy, _ ->
                calls += name to policy
                true
            },
        )

        assertTrue("repair pass requests follow-up verification", followUp)
        assertEquals(
            listOf(
                StaleBatteryWorker.WORK to ExistingPeriodicWorkPolicy.UPDATE,
                GooseMaintenanceWorker.WORK_NAME to ExistingPeriodicWorkPolicy.UPDATE,
            ),
            calls,
        )
    }

    @Test
    fun `reconcilePeriodicJobs leaves healthy scheduled work untouched and uses KEEP only when absent`() {
        val expected = GooseSchedulerPolicy.expectedPeriodicSchedules(safeMode = false, pinnedStressWidgets = 0)
        val calls = mutableListOf<Pair<String, ExistingPeriodicWorkPolicy>>()
        val followUp = GooseSchedulerPolicy.reconcilePeriodicJobs(
            expected = expected,
            pendingJobWorkIds = { setOf("uuid-battery") },
            queryWorkInfos = { name ->
                when (name) {
                    StaleBatteryWorker.WORK -> listOf(PeriodicWorkStatus("uuid-battery", WorkInfo.State.ENQUEUED))
                    GooseMaintenanceWorker.WORK_NAME -> listOf(PeriodicWorkStatus("uuid-old", WorkInfo.State.CANCELLED))
                    else -> emptyList()
                }
            },
            enqueue = { name, policy, _ ->
                calls += name to policy
                true
            },
        )

        assertTrue(followUp)
        assertEquals(
            listOf(GooseMaintenanceWorker.WORK_NAME to ExistingPeriodicWorkPolicy.KEEP),
            calls,
        )

        // When both jobs are present in JobScheduler, reconcile makes zero WorkManager writes.
        val noopCalls = mutableListOf<Pair<String, ExistingPeriodicWorkPolicy>>()
        val secondFollowUp = GooseSchedulerPolicy.reconcilePeriodicJobs(
            expected = expected,
            pendingJobWorkIds = { setOf("uuid-battery", "uuid-maint") },
            queryWorkInfos = { name ->
                when (name) {
                    StaleBatteryWorker.WORK -> listOf(PeriodicWorkStatus("uuid-battery", WorkInfo.State.ENQUEUED))
                    GooseMaintenanceWorker.WORK_NAME -> listOf(PeriodicWorkStatus("uuid-maint", WorkInfo.State.ENQUEUED))
                    else -> emptyList()
                }
            },
            enqueue = { name, policy, _ ->
                noopCalls += name to policy
                true
            },
        )
        assertFalse(secondFollowUp)
        assertTrue(noopCalls.isEmpty())
    }

    @Test
    fun `reconcilePeriodicJobs skips RUNNING workers and fails closed when JobScheduler is unavailable`() {
        val expected = GooseSchedulerPolicy.expectedPeriodicSchedules(safeMode = false, pinnedStressWidgets = 0)
        val calls = mutableListOf<Pair<String, ExistingPeriodicWorkPolicy>>()

        val runningFollowUp = GooseSchedulerPolicy.reconcilePeriodicJobs(
            expected = expected,
            pendingJobWorkIds = { emptySet() },
            queryWorkInfos = { listOf(PeriodicWorkStatus("uuid-running", WorkInfo.State.RUNNING)) },
            enqueue = { name, policy, _ ->
                calls += name to policy
                true
            },
        )
        assertTrue("running worker triggers one follow-up pass once finished", runningFollowUp)
        assertTrue(calls.isEmpty())

        val unavailableFollowUp = GooseSchedulerPolicy.reconcilePeriodicJobs(
            expected = expected,
            pendingJobWorkIds = { null },
            queryWorkInfos = { emptyList() },
            enqueue = { name, policy, _ ->
                calls += name to policy
                true
            },
        )
        assertFalse(unavailableFollowUp)
        assertTrue(calls.isEmpty())
    }
}
