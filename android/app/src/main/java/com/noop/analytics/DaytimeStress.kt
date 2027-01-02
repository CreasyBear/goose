package com.noop.analytics

/**
 * A day's stress as the pages draw it. The core works it out (`CoreStress`, Swift `DaytimeStress`); nothing here scores.
 */
object DaytimeStress {

    /** Band floor for "high" on the shared 0–3 scale (matches StressBand.High). */
    const val highBandFloor: Double = 2.0
    /** First/last local hour-of-day treated as "waking" for the timeline (06:00–22:00). */
    const val wakingStartHour: Int = 6
    const val wakingEndHour: Int = 22

    // MARK: - Output

    /**
     * One hour of the daytime timeline. [level] is the shared 0–3 stress proxy, or null when
     * the hour had too little signal to score honestly.
     */
    data class HourPoint(
        /** Hour-of-day on the LOCAL clock (0–23), the bucket this point covers. */
        val hour: Int,
        /** Unix seconds at the start of the bucket (wall-clock). */
        val startTs: Long,
        /** Shared 0–3 stress proxy for the hour, or null when no data. */
        val level: Double?,
        /** Mean HR over the hour (bpm), or null. */
        val meanHr: Double?,
        /** RMSSD over the hour's clean R-R (ms), or null (too few clean beats). */
        val rmssd: Double?,
        /** Left out because of movement or a workout, and not for a lack of heart rate. */
        val maskedForActivity: Boolean = false,
        /** Why there is no level, in the core's word (`workout`, `asleep`, `not_worn`, …). */
        val maskReason: String? = null,
    ) {
        /** True when the hour was scored (had enough HR to place on the curve). */
        val hasData: Boolean get() = level != null
    }

    /** The full daytime read: the hourly timeline plus the sustained-high summary. */
    data class Result(
        /** Every hour of the day, earliest first. One without a level says why. */
        val hours: List<HourPoint>,
        /** True when the most recent scored hours all sit in the HIGH band. */
        val sustainedHigh: Boolean,
        /** Count of trailing high hours backing [sustainedHigh] (0 when not sustained). */
        val sustainedRun: Int,
        /** Mean stress across the SCORED hours, or null when none were scorable. */
        val dayMean: Double?,
        /** Peak scored hour (highest level), or null. */
        val peak: HourPoint?,
        /** Hours left out for movement or a workout. */
        val activityMaskedHours: Int = 0,
        /** Measured minutes in the HIGH band. 0 also stands for nothing measured; `CoreStress.Day.minutes` tells the two apart. */
        val highStressMinutes: Int = 0,
        /** Scored on heart rate alone, because there was no personal HRV baseline. */
        val hrOnlyFallback: Boolean = false,
        /** [hours] with a point every half hour between them, for the line. Nothing is counted from it. */
        val timeline: List<HourPoint> = hours,
    ) {
        /** The scored hours only (level non-null), in time order. */
        val scored: List<HourPoint> get() = hours.filter { it.level != null }
    }

    /** Whether a LOCAL hour-of-day falls inside the waking window (06:00-22:00), for the widget's word about an empty curve. */
    internal fun isWakingHourOfDay(hourOfDay: Int): Boolean =
        hourOfDay >= wakingStartHour && hourOfDay < wakingEndHour
}
