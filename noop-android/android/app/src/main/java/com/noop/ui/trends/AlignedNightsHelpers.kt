package com.noop.ui.trends

import com.noop.ui.designsystem.PhaseLockNight
import com.noop.ui.designsystem.PhaseLockTrigger
import kotlin.math.abs

/** How many of [nights] carry each event. A trigger with zero has nothing to line up on. */
internal fun alignedTriggerAvailability(nights: List<PhaseLockNight>): Map<PhaseLockTrigger, Int> =
    PhaseLockTrigger.entries.associateWith { trigger -> nights.count { it.triggerEpochs[trigger] != null } }

/** "3h 42m after", "25m before" or "at": a time relative to the chosen event, in tabular words. */
internal fun alignedRelativeTimeText(relativeMinutes: Int): String {
    val magnitude = abs(relativeMinutes)
    val span = if (magnitude >= 60) "${magnitude / 60}h ${magnitude % 60}m" else "${magnitude}m"
    return when {
        relativeMinutes > 0 -> "$span after"
        relativeMinutes < 0 -> "$span before"
        else -> "at"
    }
}

/** "18m later than usual", "12m earlier than usual" or "at its usual time", against the earlier nights' median. */
internal fun alignedShiftText(shiftMinutes: Int): String = when {
    shiftMinutes > 0 -> "${shiftMinutes}m later than usual"
    shiftMinutes < 0 -> "${-shiftMinutes}m earlier than usual"
    else -> "at its usual time"
}
