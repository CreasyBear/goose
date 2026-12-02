package com.noop.stability

import com.noop.stability.GooseSchedulerPolicy.Directive
import com.noop.stability.GooseSchedulerPolicy.SchedulerId
import com.noop.widget.StressWidgetRefresh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GooseSchedulerPolicyTest {

    @Test
    fun `quarantined Forge and cloud schedulers are cancelled in Goose UI mode`() {
        val quarantined = listOf(
            SchedulerId.SELF_HOSTED_PUSH,
            SchedulerId.COACH_BRIEF,
            SchedulerId.COACH_REMINDERS,
            SchedulerId.CORE_EXERCISE_MEDIA,
        )
        for (id in quarantined) {
            assertTrue(GooseSchedulerPolicy.isQuarantinedInGoose(id))
            assertEquals(
                "Goose UI mode must cancel $id",
                Directive.CANCEL,
                GooseSchedulerPolicy.decide(id, gooseUiEnabled = true, safeMode = false),
            )
            assertEquals(
                "Legacy Forge mode keeps $id schedulable",
                Directive.SCHEDULE,
                GooseSchedulerPolicy.decide(id, gooseUiEnabled = false, safeMode = false),
            )
        }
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
                gooseUiEnabled = true,
                safeMode = false,
                pinnedWidgetCount = 0,
            ),
        )
        assertEquals(
            Directive.SCHEDULE,
            GooseSchedulerPolicy.decide(
                SchedulerId.STRESS_WIDGET_REFRESH,
                gooseUiEnabled = true,
                safeMode = false,
                pinnedWidgetCount = 2,
            ),
        )
    }

    @Test
    fun `Safe Mode suppresses optional background schedulers`() {
        assertEquals(
            Directive.SKIP,
            GooseSchedulerPolicy.decide(SchedulerId.GOOSE_MAINTENANCE, gooseUiEnabled = true, safeMode = true),
        )
        assertEquals(
            Directive.SKIP,
            GooseSchedulerPolicy.decide(SchedulerId.STALE_BATTERY, gooseUiEnabled = true, safeMode = true),
        )
        assertEquals(
            Directive.SKIP,
            GooseSchedulerPolicy.decide(
                SchedulerId.STRESS_WIDGET_REFRESH,
                gooseUiEnabled = true,
                safeMode = true,
                pinnedWidgetCount = 2,
            ),
        )
    }

    @Test
    fun `daily maintenance and stale battery are scheduled normally outside Safe Mode`() {
        assertEquals(
            Directive.SCHEDULE,
            GooseSchedulerPolicy.decide(SchedulerId.GOOSE_MAINTENANCE, gooseUiEnabled = true, safeMode = false),
        )
        assertEquals(
            Directive.SCHEDULE,
            GooseSchedulerPolicy.decide(SchedulerId.STALE_BATTERY, gooseUiEnabled = true, safeMode = false),
        )
    }
}
