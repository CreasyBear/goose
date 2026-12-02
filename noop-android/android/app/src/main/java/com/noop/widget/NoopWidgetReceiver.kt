package com.noop.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/** Manifest entry point for the home-screen widget — all rendering lives in [NoopGlanceWidget]. */
class NoopWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = NoopGlanceWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetSnapshotStore.invalidatePlacementCache()
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        WidgetSnapshotStore.invalidatePlacementCache()
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WidgetSnapshotStore.invalidatePlacementCache()
    }
}
