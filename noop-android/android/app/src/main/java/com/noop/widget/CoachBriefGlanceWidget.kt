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
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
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
import com.noop.core.runCatchingCancellable
import java.text.DateFormat
import java.util.Date

/**
 * K10: Home-screen widget showing the stored Coach morning brief (Android twin of the iOS
 * `CoachBriefWidget`). Renders purely from the `noop_widget` SharedPreferences — no network,
 * no DB. The brief is generated on a schedule by [com.noop.ui.CoachBriefScheduler] (K5) and
 * mirrored into the widget's prefs via `publishToWidget`. Tap → opens Coach.
 *
 * Design contract (PRD-K10 + D8): the widget reads STORED brief text, NEVER calls the network.
 * The brief text is generated on-device on a schedule, not live-networked in the widget.
 */
class CoachBriefGlanceWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val dark = WidgetTheme.isDark(context)
        provideContent {
            val prefs = context.getSharedPreferences("noop_widget", Context.MODE_PRIVATE)
            val (briefText, briefDateMs) = WidgetRevision.read { prefs.getString("coachBriefText", null) to prefs.getLong("coachBriefDateMs", 0L) }
            CoachBriefWidgetContent(briefText, briefDateMs, dark)
        }
    }

    companion object {
        /**
         * Redraws a placed coach widget and reports whether there was one. With none placed this is one
         * `AppWidgetManager` read and no Glance work, so an idle install pays nothing for the brief's schedule.
         */
        suspend fun refreshIfPlaced(context: Context): Boolean {
            val app = context.applicationContext
            val placed = runCatchingCancellable {
                AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, CoachBriefWidgetReceiver::class.java)).isNotEmpty()
            }.getOrDefault(false)
            if (!placed) return false
            WidgetRevision.bump()
            runCatchingCancellable { CoachBriefGlanceWidget().updateAll(app) }
            return true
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
            android.appwidget.AppWidgetManager.getInstance(context).updateAppWidget(appWidgetId, rv)
        }
    }
}

@Composable
private fun CoachBriefWidgetContent(briefText: String?, briefDateMs: Long, dark: Boolean) {
    val context = LocalContext.current
    val surface = ColorProvider(WidgetTheme.surfaceColor(dark))
    val textPrimary = ColorProvider(WidgetTheme.textPrimaryColor(dark))
    val textSecondary = ColorProvider(WidgetTheme.textSecondaryColor(dark))
    val accent = ColorProvider(WidgetTheme.briefAccentColor(dark))

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(surface)
            .cornerRadius(16.dp)
            .clickable(GooseWidgetDeepLinks.action(androidx.glance.LocalContext.current, GooseWidgetDeepLinks.coach))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.Start,
        verticalAlignment = Alignment.Top,
    ) {
        // Header: "Coach Brief" + time
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            horizontalAlignment = Alignment.Start,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = context.getString(R.string.coach_brief_widget_title),
                style = TextStyle(color = accent, fontSize = 13.sp, fontWeight = FontWeight.Bold),
            )
            Spacer(modifier = GlanceModifier.defaultWeight())
            if (briefDateMs > 0L) {
                val timeStr = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(briefDateMs))
                Text(
                    text = timeStr,
                    style = TextStyle(color = textSecondary, fontSize = 11.sp),
                )
            }
        }
        Spacer(modifier = GlanceModifier.height(8.dp))
        if (briefText == null) {
            Text(
                text = context.getString(R.string.coach_brief_widget_empty),
                style = TextStyle(color = textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium),
            )
            Spacer(modifier = GlanceModifier.height(4.dp))
            Text(
                text = context.getString(R.string.coach_brief_widget_enable),
                style = TextStyle(color = textSecondary, fontSize = 11.sp),
            )
        } else {
            // Show the first few lines of the brief, capped so it fits the widget.
            val displayText = briefText.lines().filter { it.isNotBlank() }.take(4).joinToString("\n")
            Text(
                text = displayText,
                style = TextStyle(color = textPrimary, fontSize = 12.sp),
            )
        }
    }
}
