package com.noop.ui.device

import android.content.Context
import com.noop.prefs.BiofeedbackPrefs
import com.noop.prefs.InactivityPrefs
import com.noop.prefs.NotifPrefs

/**
 * What the strap buzzes for besides the wake alarm. One switch stands over all of them, `NotifPrefs.MASTER`, which each sender asks as
 * well. No page shows it: turning an alert on turns it on, and turning the last one off turns it off.
 */
internal enum class WristAlert {
    Calls, Apps, SittingStill, Stress;

    /** An alert that was stored under a switch that is off does not buzz, so it is off. */
    fun isOn(context: Context): Boolean = master(context) && isStored(context)

    fun turn(context: Context, on: Boolean) {
        if (on && !master(context)) {
            // They stood as off, so they do not come on with this one.
            for (other in entries) if (other != this) other.store(context, false)
            NotifPrefs.setBool(context, NotifPrefs.MASTER, true)
        }
        store(context, on)
        if (entries.none { it.isStored(context) }) NotifPrefs.setBool(context, NotifPrefs.MASTER, false)
    }

    private fun isStored(context: Context): Boolean = when (this) {
        Calls -> NotifPrefs.getBool(context, NotifPrefs.CALLS_MASTER, false)
        Apps -> NotifPrefs.getBool(context, NotifPrefs.ALL_OTHER, false)
        SittingStill -> InactivityPrefs.enabled(context)
        // The buzz is the check-in's nudge, and needs both.
        Stress -> BiofeedbackPrefs.checkInEnabled(context) && BiofeedbackPrefs.autoNudge(context)
    }

    private fun store(context: Context, on: Boolean) {
        when (this) {
            // One switch for both kinds of call. The controller still asks each.
            Calls -> for (key in listOf(NotifPrefs.CALLS_MASTER, NotifPrefs.CALLS_PHONE, NotifPrefs.CALLS_VOIP)) NotifPrefs.setBool(context, key, on)
            Apps -> NotifPrefs.setBool(context, NotifPrefs.ALL_OTHER, on)
            SittingStill -> InactivityPrefs.setBool(context, InactivityPrefs.ENABLED, on)
            Stress -> {
                BiofeedbackPrefs.setAutoNudge(context, on)
                if (on) BiofeedbackPrefs.setCheckInEnabled(context, true)
            }
        }
    }

    companion object {
        private fun master(context: Context) = NotifPrefs.getBool(context, NotifPrefs.MASTER, false)
    }
}
