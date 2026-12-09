package com.noop.ui.goals

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.noop.R
import com.noop.core.CoreGoals
import com.noop.prefs.UnitSystem
import com.noop.ui.UnitFormatter
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The core's raw goal values (`CoreGoals`) in the wearer's words, from the `forge_goals_*` / `goals_*` catalogues.
 * [metricRes] is the one metric word map: the Goals widget and the R5-07 surfaces call it instead of keeping a copy.
 */
internal object GoalsWords {
    fun metricRes(metric: String): Int = when (metric) {
        "workouts" -> R.string.forge_goals_m_workouts
        "trainingMinutes" -> R.string.forge_goals_m_training_minutes
        "distance" -> R.string.forge_goals_m_distance
        "stepDays" -> R.string.forge_goals_m_step_days
        "sleepNights" -> R.string.forge_goals_m_sleep_nights
        "sleepAverage" -> R.string.forge_goals_m_sleep_average
        "zoneMinutes" -> R.string.forge_goals_m_zone_minutes
        "workingSets" -> R.string.forge_goals_m_working_sets
        "activeEnergy" -> R.string.forge_goals_m_active_energy
        "restDays" -> R.string.forge_goals_m_rest_days
        "hydrationDays" -> R.string.forge_goals_m_hydration_days
        "habitDays" -> R.string.forge_goals_m_habit_days
        "strengthMinutes" -> R.string.forge_goals_m_strength_minutes
        "moderateMinutes" -> R.string.forge_goals_m_moderate_minutes
        else -> R.string.forge_goals_m_vigorous_minutes
    }

    fun stateRes(state: String): Int = when (state) {
        "achieved" -> R.string.forge_goals_s_achieved
        "ahead" -> R.string.forge_goals_s_ahead
        "onTrack" -> R.string.forge_goals_s_on_track
        "close" -> R.string.forge_goals_s_close
        "behind" -> R.string.forge_goals_s_behind
        "outOfReach" -> R.string.forge_goals_s_out_of_reach
        "protected" -> R.string.forge_goals_s_protected
        "starting" -> R.string.forge_goals_s_starting
        else -> R.string.forge_goals_s_no_data
    }

    fun healthRes(health: String): Int = when (health) {
        "decisionNeeded" -> R.string.forge_goals_h_decision
        "atRisk" -> R.string.forge_goals_h_at_risk
        "attention" -> R.string.forge_goals_h_attention
        "onTrack" -> R.string.forge_goals_s_on_track
        "paused" -> R.string.forge_goals_paused_one
        else -> R.string.forge_goals_h_building
    }

    fun pastRes(status: String): Int = when (status) {
        "achieved" -> R.string.forge_goals_past_reached
        "archived" -> R.string.forge_goals_past_archived
        else -> R.string.forge_goals_past_set_aside
    }

    fun slotRes(slot: String): Int = when (slot) {
        "steps" -> R.string.forge_goals_slot_steps
        "sleep" -> R.string.forge_goals_slot_sleep
        else -> R.string.forge_goals_slot_active
    }

    /** A daily slot's value as its slot reads it ("8,000 steps", "7.5 h", "500 kcal"). */
    @Composable
    fun slotValue(slot: String, value: Double): String = when (slot) {
        "steps" -> stringResource(R.string.forge_goals_steps_value, NumberFormat.getIntegerInstance().format(value.roundToInt()))
        "sleep" -> stringResource(R.string.forge_goals_hours_value, number(value, 1))
        else -> stringResource(R.string.forge_goals_kcal_value, NumberFormat.getIntegerInstance().format(value.roundToInt()))
    }

    fun failureRes(error: String?): Int = when (error) {
        "limitReached" -> R.string.forge_goals_limit
        "duplicate", "conflict", "sameMeasure" -> R.string.forge_goals_duplicate
        "missing" -> R.string.forge_goals_gone
        else -> R.string.forge_goals_failed
    }

    fun number(value: Double, decimals: Int): String =
        NumberFormat.getNumberInstance(Locale.getDefault()).apply { maximumFractionDigits = decimals; minimumFractionDigits = 0 }.format(value)

    /** A period goal's figure in its metric's unit; distance follows the wearer's unit system. */
    fun figure(metric: String, value: Double, system: UnitSystem): String = when (metric) {
        "distance" -> number(if (system == UnitSystem.IMPERIAL) UnitFormatter.kmToMiles(value) else value, 1)
        "sleepAverage" -> number(value, 1)
        else -> number(value, 0)
    }

    /** "3 of 4" for a count or sum (never a slash, which reads as a date), the mean alone for an average goal. */
    @Composable
    fun progress(goal: CoreGoals.Period, system: UnitSystem): String =
        if (goal.aggregation == "average") figure(goal.metric, goal.current, system)
        else stringResource(R.string.goals_value_of, figure(goal.metric, goal.current, system), figure(goal.metric, goal.periodTarget, system))
}

/**
 * Where a goal stands, in one of the page's state words. A weekly or monthly goal is read against the same
 * `paceFraction` its bar's tick is drawn at, with the engine's own margins (`PeriodGoalPace.aheadMargin`,
 * `sumTolerance`, half a unit for counts), so a word can never disagree with the tick beside it.
 */
internal enum class GoalCourse(val wordRes: Int) {
    BEHIND(R.string.goals_w_behind),
    TO_DO(R.string.goals_w_to_do),
    ON_TRACK(R.string.goals_w_on_track),
    AHEAD(R.string.goals_w_ahead),
    DONE(R.string.goals_w_done),
    NOT_STARTED(R.string.goals_w_not_started),
    PAUSED(R.string.goals_w_paused);

    val onCourse: Boolean get() = this == ON_TRACK || this == AHEAD || this == DONE
    /** Not-started and paused goals are left out of "n of N on course". */
    val started: Boolean get() = this != NOT_STARTED && this != PAUSED

    companion object {
        // Mirrors of `PeriodGoalPace` (StrandAnalytics): the lead past the tick that reads as ahead, and how far
        // behind it a sum or a count may trail and still read as on track.
        const val AHEAD_MARGIN = 0.15
        const val SUM_TOLERANCE = 0.10
        const val UNIT_TOLERANCE = 0.5

        fun of(p: CoreGoals.Period): GoalCourse {
            if (p.status == "paused" || p.state == "protected") return PAUSED
            if (p.state == "achieved" || (p.periodTarget > 0 && p.current >= p.periodTarget)) return DONE
            // The engine's `starting` covers a period's first days; once anything is counted the goal has started and
            // is read against its tick like any other (A-07). Not started is strictly nothing counted yet.
            if (p.state == "noData" || (p.state == "starting" && p.current <= 0)) return NOT_STARTED
            if (p.state == "outOfReach") return BEHIND
            // An average goal has no tick: its line is the target itself, so the engine's word stands.
            val pace = p.paceFraction ?: return when (p.state) {
                "ahead" -> AHEAD
                "onTrack", "starting" -> ON_TRACK
                else -> BEHIND
            }
            val whole = p.aggregation != "sum"
            val target = p.periodTarget
            val lead = p.fraction - pace
            val aheadBy = maxOf(AHEAD_MARGIN, if (whole && target > 0) 1 / target else 0.0)
            val tolerance = if (!whole) SUM_TOLERANCE else if (target > 0) UNIT_TOLERANCE / target else 0.0
            return when {
                lead >= aheadBy && p.current > 0 -> AHEAD
                lead >= -tolerance -> ON_TRACK
                else -> BEHIND
            }
        }

        fun of(g: CoreGoals.LongTerm): GoalCourse = when {
            g.status == "paused" || g.health == "paused" -> PAUSED
            (g.progress ?: 0.0) >= 1.0 -> DONE
            g.health == "onTrack" -> ON_TRACK
            g.health == "atRisk" || g.health == "attention" || g.health == "decisionNeeded" -> BEHIND
            else -> NOT_STARTED
        }

        fun of(a: CoreGoals.Action): GoalCourse = if (a.isCompleted) DONE else TO_DO
    }
}
