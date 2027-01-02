package com.noop.ui.device

import com.noop.ui.AppViewModel

/**
 * One wake time for the phone and the strap, over the two alarms that Android keeps for the strap. The one that goes with the phone's alarm
 * follows its time and its days, and is silent without it. The one of the strap's own rings without the phone's, by a time and days that it
 * keeps for itself. So with the phone's alarm off the strap gets its own, with the wake time written into it.
 */
internal class WakeAlarm(private val viewModel: AppViewModel) {
    private val phoneRings get() = viewModel.phoneAlarmEnabled.value
    private val goesWithPhone get() = viewModel.buzzWhoop4Enabled.value
    private val isOwn get() = viewModel.smartAlarmEnabled.value

    /** The strap's own alarm is at the wake time, on each day. */
    private val ownFollows
        get() = viewModel.smartAlarmMinutes.value == viewModel.phoneAlarmTargetMinutes.value &&
            viewModel.smartAlarmWeekdays.value == viewModel.phoneAlarmWeekdays.value &&
            viewModel.smartAlarmDayOverrides.value == viewModel.phoneAlarmDayOverrides.value

    fun turnStrap(on: Boolean) {
        when {
            !on -> {
                if (isOwn) viewModel.setSmartAlarmEnabled(false)
                if (goesWithPhone) viewModel.setBuzzWhoop4Enabled(false)
            }
            phoneRings -> viewModel.setBuzzWhoop4Enabled(true)
            else -> {
                writeOwn()
                viewModel.setSmartAlarmEnabled(true)
            }
        }
    }

    /** False when the phone does not allow alarms at an exact time. Nothing changed then. */
    fun turnPhone(on: Boolean): Boolean {
        if (on) {
            // It is stored from an earlier time and did nothing, so the strap stood as off. It does not come on with the phone's.
            val wasIdle = goesWithPhone && !phoneRings
            if (wasIdle && viewModel.canScheduleExactAlarms()) viewModel.setBuzzWhoop4Enabled(false)
            if (!viewModel.setPhoneAlarmEnabled(true)) return false
            if (isOwn && ownFollows) followPhone()
            return true
        }
        // The strap goes on buzzing. It has its own alarm before the phone's goes, so there is no moment without one.
        if (goesWithPhone && phoneRings && !isOwn) {
            writeOwn()
            viewModel.setSmartAlarmEnabled(true)
        }
        viewModel.setPhoneAlarmEnabled(false)
        if (goesWithPhone) viewModel.setBuzzWhoop4Enabled(false)
        return true
    }

    /** A change of the days or of one day's time. The strap's own alarm goes along when it did before. */
    fun change(write: () -> Unit) {
        val follows = isOwn && ownFollows
        write()
        if (follows) writeOwn()
    }

    /** The strap had a time of its own, and is to buzz at the wake time instead. */
    fun useWakeTime() = if (phoneRings) followPhone() else writeOwn()

    private fun followPhone() {
        viewModel.setBuzzWhoop4Enabled(true)
        viewModel.setSmartAlarmEnabled(false)
    }

    private fun writeOwn() {
        viewModel.setSmartAlarmMinutes(viewModel.phoneAlarmTargetMinutes.value)
        viewModel.setSmartAlarmWeekdays(viewModel.phoneAlarmWeekdays.value)
        for (day in 1..7) viewModel.setSmartAlarmDayOverride(day, viewModel.phoneAlarmDayOverrides.value[day])
    }

    companion object {
        /** Whether the strap buzzes at all by the settings. */
        fun buzzes(own: Boolean, withPhone: Boolean, phoneRings: Boolean): Boolean = own || (withPhone && phoneRings)
    }
}
