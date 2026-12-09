package com.noop.ui.goals

import com.noop.core.CoreGoals
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * One clock, one tick, one word (DESIGN-SPEC-R5 §4.2). For a linear goal the engine's `paceFraction` is the elapsed
 * share of the period and `daysLeft` the days after today; the state word beside a bar is read against that same tick
 * with the engine's margins, so the word moves exactly when the fill crosses the tick's tolerances.
 */
class GoalPaceGoldenTest {
    /** Tue 8 Dec 2026, 19:42, in the week of Mon 7 Dec and the month of December. */
    private val now = LocalDateTime.of(2026, 12, 8, 19, 42)

    private fun clock(start: LocalDate, days: Int): Triple<Double, Int, Int> {
        val elapsed = Duration.between(start.atStartOfDay(), now).toMinutes() / 60.0
        val todayIndex = (now.toLocalDate().toEpochDay() - start.toEpochDay()).toInt()
        return Triple(elapsed / (days * 24.0), todayIndex, days - (todayIndex + 1))
    }

    private fun period(current: Double, target: Double, pace: Double?, aggregation: String = "count", state: String = "onTrack",
                       status: String = "active") = CoreGoals.Period(
        id = "g", metric = "workouts", period = "week", status = status, target = target, threshold = null,
        sportFilter = emptyList(), parentGoalId = null, periodStart = "2026-12-07", periodDays = emptyList(),
        todayIndex = 1, daysLeft = 5, current = current, periodTarget = target, fraction = current / target,
        paceFraction = pace, remaining = target - current, requiredPerDay = null, state = state, isProtected = false,
        dayValues = emptyList(), restDays = emptyList(), history = emptyList(), currentStreak = 0, bestStreak = 0,
        counted = emptyList(), notCounted = emptyList(), suggestedDays = emptyList(), aggregation = aggregation,
        step = 1.0, rangeLow = 1.0, rangeHigh = 14.0,
    )

    @Test
    fun theClockGivesTheTickAndTheDaysLeft() {
        val (week, weekToday, weekLeft) = clock(LocalDate.of(2026, 12, 7), 7)
        assertEquals(43.7 / 168, week, 1e-3)
        assertEquals(0.26, week, 0.005)
        assertEquals(1, weekToday)
        assertEquals(5, weekLeft)
        val (month, _, monthLeft) = clock(LocalDate.of(2026, 12, 1), 31)
        assertEquals(187.7 / 744, month, 1e-3)
        assertEquals(0.25, month, 0.005)
        assertEquals(23, monthLeft)
    }

    @Test
    fun aCountGoalsWordFollowsItsFillAcrossTheTick() {
        val (pace) = clock(LocalDate.of(2026, 12, 7), 7)
        // 4 workouts: on track within half a workout behind the tick, ahead once a whole workout past it.
        val words = (0..4).map { GoalCourse.of(period(it.toDouble(), 4.0, pace)) }
        assertEquals(listOf(GoalCourse.BEHIND, GoalCourse.ON_TRACK, GoalCourse.ON_TRACK, GoalCourse.AHEAD, GoalCourse.DONE), words)
    }

    @Test
    fun aSumGoalsWordUsesTheTenPercentTolerance() {
        val (pace) = clock(LocalDate.of(2026, 12, 7), 7)
        // 150 Zone 2 minutes, tick at 0.26: 96 is 0.64 (ahead), 30 is 0.20 (within 10 %), 20 is 0.13 (behind).
        assertEquals(GoalCourse.AHEAD, GoalCourse.of(period(96.0, 150.0, pace, "sum")))
        assertEquals(GoalCourse.ON_TRACK, GoalCourse.of(period(30.0, 150.0, pace, "sum")))
        assertEquals(GoalCourse.BEHIND, GoalCourse.of(period(20.0, 150.0, pace, "sum")))
    }

    @Test
    fun theSameFillTurnsFromAheadToBehindAsTheWeekRunsOn() {
        val at = listOf(10L, 43L, 84L, 118L).map { h -> Duration.ofHours(h).toMinutes() / 60.0 / 168.0 }
        // 2 of 4 workouts: Monday morning, Tuesday evening, Thursday noon, Friday night.
        assertEquals(
            listOf(GoalCourse.AHEAD, GoalCourse.ON_TRACK, GoalCourse.ON_TRACK, GoalCourse.BEHIND),
            at.map { GoalCourse.of(period(2.0, 4.0, it)) },
        )
    }

    @Test
    fun pausedNotStartedAndAverageGoalsKeepTheEnginesWord() {
        assertEquals(GoalCourse.PAUSED, GoalCourse.of(period(0.0, 4.0, 0.5, status = "paused")))
        assertEquals(GoalCourse.PAUSED, GoalCourse.of(period(0.0, 4.0, 0.5, state = "protected")))
        assertEquals(GoalCourse.NOT_STARTED, GoalCourse.of(period(0.0, 4.0, 0.05, state = "starting")))
        // A-07: the engine's `starting` with anything counted is started and read against its tick, never `not started`.
        assertEquals(GoalCourse.ON_TRACK, GoalCourse.of(period(1.0, 4.0, 0.12, state = "starting")))
        assertEquals(GoalCourse.NOT_STARTED, GoalCourse.of(period(0.0, 4.0, null, state = "noData")))
        assertEquals(GoalCourse.ON_TRACK, GoalCourse.of(period(3.0, 7.5, null, "average", "starting")))
        assertEquals(GoalCourse.AHEAD, GoalCourse.of(period(8.1, 7.5, null, "average", "ahead").copy(current = 7.0, fraction = 0.93)))
        assertEquals(GoalCourse.BEHIND, GoalCourse.of(period(6.0, 7.5, null, "average", "close")))
    }

    @Test
    fun theBarsTickIsTheEnginesPaceAsACollapsedBand() {
        val line = GoalLine("g", "week", GoalKind.PERIOD, "Workouts", GoalCourse.ON_TRACK, 0.5f, 0.26f, "2 of 4", "", "")
        assertEquals(0.26f..0.26f, paceBand(line))
        assertEquals(null, paceBand(line.copy(pace = null)))
        // The plot and the list share one order: behind first.
        val order = listOf(GoalCourse.DONE, GoalCourse.BEHIND, GoalCourse.ON_TRACK).map { line.copy(id = it.name, course = it) }
        assertEquals(listOf("BEHIND", "ON_TRACK", "DONE"), order.behindFirst().map { it.id })
    }
}
