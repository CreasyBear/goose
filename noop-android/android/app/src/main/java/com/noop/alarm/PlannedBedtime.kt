package com.noop.alarm

import android.content.Context
import com.noop.biohack.Bedtime
import com.noop.biohack.BiologicalDayWindow
import com.noop.core.CoreBedtime
import com.noop.domain.GooseSessionClocks
import com.noop.ui.sleep.GooseSleepPlannerLogic
import com.noop.sample.inSample
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar

/**
 * The bedtime the wearer set: what the core is told ([of]), and what may be stored ([given]). A time nobody set is never put in its
 * place.
 */
object PlannedBedtime {
    /**
     * The bed-by that the sleep planner shows ([GooseSleepPlannerLogic.tonight]), as epoch seconds, when it is a bedtime of [day]
     * ([BiologicalDayWindow.bedtimeOfDay]). The planner alone says which wake it is for and when: nothing of that is worked out here.
     * It plans one night, so no more than one day has an answer. Its factory wake time is no plan: a wake time counts once the wearer
     * chose one, or turned on the alarm or the wind-down that leads this bed-by.
     */
    fun on(context: Context, day: LocalDate, zone: ZoneId, now: Instant = GooseSessionClocks.current().now()): Long? {
        if (inSample()) return null
        val alarm = SmartAlarmStore.from(context)
        val tonight = GooseSleepPlannerLogic.tonight(context, now.toEpochMilli(), zone)
        // `Calendar.DAY_OF_WEEK` of the day the deadline is on, as the alarm keeps its days.
        val weekday = tonight.deadline.dayOfWeek.value % 7 + Calendar.SUNDAY
        val isChosen = alarm.wakeTimeChosen || alarm.enabled || weekday in alarm.targetOverrides || WindDownStore.from(context).enabled
        if (!isChosen) return null
        return BiologicalDayWindow.of(day, zone).bedtimeOfDay(tonight.bedBy.toEpochSecond(), zone)
    }

    /**
     * The bedtime the wearer set for [day]: the [logged] one, else the planned one, else null. Only what is stored about bedtime asks
     * this, because no usual or assumed one may be stored. Every figure asks [of]. The sample person has no planner, so Sample Mode has
     * the logged one only.
     */
    fun given(context: Context, day: LocalDate, zone: ZoneId, logged: Long?): Long? =
        BiologicalDayWindow.of(day, zone).bedtimeOfDay(logged, zone) ?: plan(context, day, zone)

    /**
     * The bedtime behind every figure "at bedtime" of [day]. The core decides it from the [logged] one, the plan and the nights, and the
     * iPhone asks the same. Blocking (JNI and SQLite): off the main thread only.
     */
    fun of(context: Context, day: LocalDate, zone: ZoneId, logged: Long?): Bedtime {
        val planned = plan(context, day, zone)
        return CoreBedtime.read(day, zone, logged, planned) ?: Bedtime.withoutNights(day, zone, logged, planned)
    }

    private fun plan(context: Context, day: LocalDate, zone: ZoneId): Long? =
        if (inSample()) null else on(context, day, zone)
}
