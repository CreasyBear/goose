package com.noop.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.LocalContext
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.noop.R
import com.noop.core.CoreGoals
import com.noop.core.CoreRead
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.MainActivity
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fork (DX23876), Android parity plan 2.3: the goals widget (iOS `NOOPGoalWidget`): the goals Today's card picks
 * (`GoalSpotlight`, up to three that need a look first), each with its progress, and how many daily goals are done.
 * Renders purely from the `noop_widget` preferences the app writes whenever it shows the goals; never reads the store.
 */
class GoalsGlanceWidget : GlanceAppWidget() {
    data class Goal(val name: String, val progress: String, val fraction: Double, val state: String)

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val dark = WidgetTheme.isDark(context)
        // Read inside the composition: `publish`'s `updateAll` recomposes a session that is still running rather
        // than calling `provideGlance` again, so a read out here kept showing what the session started with.
        provideContent {
            val (goals, summary) = stored(context)
            GoalsWidgetContent(goals, summary, dark)
        }
    }

    override fun onCompositionError(
        context: Context,
        glanceId: GlanceId,
        appWidgetId: Int,
        throwable: Throwable,
    ) {
        runCatching {
            val rv = android.widget.RemoteViews(context.packageName, R.layout.noop_widget_error)
            AppWidgetManager.getInstance(context).updateAppWidget(appWidgetId, rv)
        }
    }

    private fun stored(context: Context): Pair<List<Goal>, String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        val o = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        val goals = o?.optJSONArray("goals")?.let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }
                .map { Goal(it.getString("name"), it.getString("progress"), it.optDouble("fraction", 0.0), it.optString("state")) }
        }.orEmpty()
        return goals to o?.optString("summary").orEmpty()
    }

    companion object {
        private const val PREFS = "noop_widget"
        private const val KEY = "goalsWidget"

        /** Whether a goals widget is on the home screen; without one there is nothing to refresh. */
        fun isPlaced(context: Context): Boolean {
            val app = context.applicationContext
            return AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, GoalsWidgetReceiver::class.java)).isNotEmpty()
        }

        /** Stores what the widget draws and redraws it, only when a goals widget is placed and something changed. */
        suspend fun publish(context: Context, goals: List<Goal>, summary: String) {
            val app = context.applicationContext
            if (!isPlaced(app)) return
            val json = JSONObject().put("summary", summary).put("goals", JSONArray(goals.map {
                JSONObject().put("name", it.name).put("progress", it.progress).put("fraction", it.fraction).put("state", it.state)
            })).toString()
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getString(KEY, null) == json) return
            prefs.edit().putString(KEY, json).apply()
            runCatching { GoalsGlanceWidget().updateAll(app) }
        }
    }
}

/** Manifest entry point for the goals widget. */
class GoalsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = GoalsGlanceWidget()
}

@Composable
private fun GoalsWidgetContent(goals: List<GoalsGlanceWidget.Goal>, summary: String, dark: Boolean) {
    val context = LocalContext.current
    val surface = ColorProvider(WidgetTheme.surfaceColor(dark))
    val textPrimary = ColorProvider(WidgetTheme.textPrimaryColor(dark))
    val textSecondary = ColorProvider(WidgetTheme.textSecondaryColor(dark))
    val accent = WidgetTheme.strainColor(dark)
    val track = WidgetTheme.trackColor(dark)
    Column(
        modifier = GlanceModifier.fillMaxSize().background(surface).cornerRadius(16.dp)
            .clickable(actionStartActivity<MainActivity>()).padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.Start, verticalAlignment = Alignment.Top,
    ) {
        Text(context.getString(R.string.forge_goals_more_title),
             style = TextStyle(color = ColorProvider(accent), fontSize = 13.sp, fontWeight = FontWeight.Bold))
        if (summary.isNotEmpty()) Text(summary, style = TextStyle(color = textSecondary, fontSize = 11.sp))
        Spacer(GlanceModifier.height(8.dp))
        if (goals.isEmpty()) {
            Text(context.getString(R.string.forge_gw_empty),
                 style = TextStyle(color = textSecondary, fontSize = 12.sp))
        }
        goals.take(3).forEach { goal ->
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(goal.name, maxLines = 1, modifier = GlanceModifier.defaultWeight(),
                     style = TextStyle(color = textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium))
                Text(goal.progress, style = TextStyle(color = textPrimary, fontSize = 13.sp))
            }
            LinearProgressIndicator(progress = goal.fraction.coerceIn(0.0, 1.0).toFloat(),
                                    modifier = GlanceModifier.fillMaxWidth().height(4.dp),
                                    color = ColorProvider(accent), backgroundColor = ColorProvider(track))
            if (goal.state.isNotEmpty()) Text(goal.state, style = TextStyle(color = textSecondary, fontSize = 10.sp))
            Spacer(GlanceModifier.height(6.dp))
        }
    }
}

internal suspend fun refreshGoalsWidget(context: Context) {
    if (!GoalsGlanceWidget.isPlaced(context) || !CoreRead.isOpen) return
    val output = CoreGoals.snapshot(context, dismissedTrainingWorkouts(context)) ?: return
    val (goals, summary) = goalsWidgetContent(context, output)
    GoalsGlanceWidget.publish(context, goals, summary)
}

internal fun goalsWidgetContent(
    context: Context,
    output: CoreGoals.Output,
): Pair<List<GoalsGlanceWidget.Goal>, String> {
    val spot = output.spotlight
    val chosen = spot.rows.mapNotNull { row ->
        if (row.kind == "period") {
            output.period.firstOrNull { it.id == row.id }?.let { periodWidgetGoal(context, it) }
        } else {
            output.longTerm.firstOrNull { it.id == row.id }?.let {
                GoalsGlanceWidget.Goal(
                    name = it.title,
                    progress = it.progress?.let { p -> "${(p * 100).roundToInt()} %" } ?: "",
                    fraction = it.progress ?: 0.0,
                    state = it.statusText ?: context.getString(goalHealthWordRes(it.health)),
                )
            }
        }
    }
    val open = output.period.filter { it.status == "active" }
    val goals = chosen.ifEmpty {
        (open.filter { it.period == "week" } + open.filter { it.period == "month" })
            .take(3)
            .map { periodWidgetGoal(context, it) }
    }
    val summary = buildList {
        if (spot.dailyTotal > 0) add(context.getString(R.string.forge_goals_done_count, spot.dailyDone, spot.dailyTotal))
        if (spot.weekTotal > 0) add(context.getString(R.string.forge_goals_week_on_course, spot.weekOnCourse, spot.weekTotal))
    }.joinToString(" · ")
    return goals to summary
}

private fun periodWidgetGoal(context: Context, goal: CoreGoals.Period) = GoalsGlanceWidget.Goal(
    name = goalShortName(context, goal),
    progress = goalProgressText(context, goal),
    fraction = goal.fraction.coerceIn(0.0, 1.0),
    state = context.getString(goalStateWordRes(goal.state)),
)

private fun goalImperialDistance(context: Context): Boolean =
    UnitPrefs.distanceSystem(context) == UnitSystem.IMPERIAL

private fun goalNumber(context: Context, value: Double, metric: String): String {
    val shown = if (metric == "distance" && goalImperialDistance(context)) value / 1.609344 else value
    val format = NumberFormat.getNumberInstance(Locale.getDefault())
    return when (metric) {
        "distance" -> format.apply { maximumFractionDigits = 1; minimumFractionDigits = 0 }.format(shown)
        "sleepAverage" -> format.apply { maximumFractionDigits = 1; minimumFractionDigits = 1 }.format(shown)
        else -> format.format(shown.roundToInt())
    }
}

private fun goalUnit(context: Context, metric: String): String = when (metric) {
    "workouts" -> context.getString(R.string.forge_goals_u_workouts)
    "trainingMinutes", "zoneMinutes", "strengthMinutes", "moderateMinutes", "vigorousMinutes" ->
        context.getString(R.string.forge_goals_u_min)
    "distance" -> if (goalImperialDistance(context)) "mi" else "km"
    "sleepAverage" -> context.getString(R.string.forge_goals_u_h)
    "workingSets" -> context.getString(R.string.forge_goals_u_sets)
    "activeEnergy" -> "kcal"
    else -> context.getString(R.string.forge_goals_u_days)
}

private fun goalProgressText(context: Context, goal: CoreGoals.Period): String =
    if (goal.aggregation == "average") "${goalNumber(context, goal.current, goal.metric)} ${goalUnit(context, goal.metric)}"
    else "${goalNumber(context, goal.current, goal.metric)}/${goalNumber(context, goal.periodTarget, goal.metric)}"

private fun goalShortName(context: Context, goal: CoreGoals.Period): String = when (goal.metric) {
    "stepDays" -> context.getString(
        R.string.forge_goals_steps_name,
        NumberFormat.getIntegerInstance(Locale.getDefault()).format((goal.threshold ?: 8_000.0).roundToInt()),
    )
    "sleepNights" -> context.getString(
        R.string.forge_goals_nights_name,
        NumberFormat.getNumberInstance(Locale.getDefault()).apply { maximumFractionDigits = 1 }.format(goal.threshold ?: 7.0),
    )
    "habitDays" -> goal.habitKey
        ?.replace('_', ' ')
        ?.replaceFirstChar { it.uppercase() }
        ?: context.getString(goalMetricLabelRes(goal.metric))
    else -> context.getString(goalMetricLabelRes(goal.metric))
}

private fun goalMetricLabelRes(metric: String): Int = when (metric) {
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

private fun goalStateWordRes(state: String): Int = when (state) {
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

private fun goalHealthWordRes(health: String): Int = when (health) {
    "decisionNeeded" -> R.string.forge_goals_h_decision
    "atRisk" -> R.string.forge_goals_h_at_risk
    "attention" -> R.string.forge_goals_h_attention
    "onTrack" -> R.string.forge_goals_s_on_track
    "paused" -> R.string.forge_goals_paused_one
    else -> R.string.forge_goals_h_building
}
