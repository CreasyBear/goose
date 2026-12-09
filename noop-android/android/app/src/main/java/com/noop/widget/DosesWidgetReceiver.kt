package com.noop.widget

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/** Manifest entry point for the doses widget — all rendering lives in [DosesGlanceWidget]. */
class DosesWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = DosesGlanceWidget()

    /** First widget placed: one reconcile, which arms a wake only if a dose will come due. */
    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        DoseDueLoop.requestReconcile(context)
    }

    /** Last widget removed: reconcile again, which drops the wake when reminders are off too. */
    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        DoseDueLoop.requestReconcile(context)
    }
}
