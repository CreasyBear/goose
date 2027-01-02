package com.noop.ui.sleep

import android.content.Context
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.biohack.Bedtime
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.againstLimit
import com.noop.biohack.format.defaultNeed
import com.noop.biohack.format.nothingRings
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.core.CoreBedtime
import com.noop.core.CoreRead
import com.noop.core.TonightNeed
import com.noop.data.GooseStoreGateway
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.sample.inSample
import com.noop.ui.designsystem.components.GooseLevelCurve
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.GooseTrack
import com.noop.ui.device.StrapAlarmShown
import com.noop.ui.journal.JournalDay
import com.noop.ui.journal.JournalLevels
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.TodayLevels
import com.noop.ui.today.TodayScale
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.GregorianCalendar

internal const val SAMPLE_PLANNER_WAKE_MINUTE = 7 * 60

/** True whenever either sample boundary is active (`:sample` process or in-process [GooseSampleSandbox]). */
internal fun isSamplePlannerMode(context: Context): Boolean =
    inSample() || GooseSampleSandbox.isSampleActive(context)

/** How much of what tonight needs the user plans to sleep. Both phones have the same three. The store is `WindDownStore.tierPercent`. */
internal enum class SleepTarget(val percent: Int, val text: String) {
    Peak(100, "Peak"), Perform(85, "Perform"), GetBy(70, "Get by");

    companion object {
        fun of(percent: Int): SleepTarget = entries.firstOrNull { it.percent == percent } ?: Peak
    }
}

/** The wake time that ends a night. */
internal data class SleepWake(
    val at: Long,
    /** Minutes after midnight. */
    val minute: Int,
    /** `Calendar.DAY_OF_WEEK`, as the alarm keeps its days. */
    val weekday: Int,
    /** This weekday has a time of its own, so a change is for it alone. */
    val hasOwnTime: Boolean,
) {
    companion object {
        /** The next time after [bed] that the clock shows [minute] (minutes after midnight), without per-weekday overrides. */
        fun afterMinute(bed: Long, minute: Int, zone: ZoneId): SleepWake {
            fun wake(day: LocalDate): SleepWake {
                val weekday = day.dayOfWeek.value % 7 + Calendar.SUNDAY
                return SleepWake(day.atTime(minute / 60, minute % 60).atZone(zone).toEpochSecond(), minute, weekday, hasOwnTime = false)
            }
            val evening = Instant.ofEpochSecond(bed).atZone(zone).toLocalDate()
            return wake(evening).takeIf { it.at > bed } ?: wake(evening.plusDays(1))
        }

        /** The next time after [bed] that the clock shows the wake time of its day. */
        fun after(bed: Long, alarm: SmartAlarmStore, zone: ZoneId): SleepWake {
            fun wake(day: LocalDate): SleepWake {
                val weekday = day.dayOfWeek.value % 7 + Calendar.SUNDAY
                val minute = alarm.targetFor(weekday)
                return SleepWake(day.atTime(minute / 60, minute % 60).atZone(zone).toEpochSecond(), minute, weekday, weekday in alarm.targetOverrides)
            }
            val evening = Instant.ofEpochSecond(bed).atZone(zone).toLocalDate()
            return wake(evening).takeIf { it.at > bed } ?: wake(evening.plusDays(1))
        }
    }
}

/** Tonight as the planner shows it, whichever day the other pages show. */
internal data class SleepTonight(
    val bed: Bedtime,
    val wake: SleepWake,
    val target: SleepTarget,
    /** Null when the core could not read it. */
    val need: TonightNeed?,
    /** From how many nights there is a debt, and a need of the user's own. */
    val nightsForDebt: Int,
    val nightsForNeed: Int,
    /** When the phone's alarm rings next, at the latest. Null while it is off, and while the phone does not let it ring. */
    val rings: Long?,
    val isPhoneAlarmOn: Boolean,
    val asleepMinutes: Double?,
    val nightsRecorded: Int?,
) {
    val inBedMinutes: Double get() = (wake.at - bed.epochSec) / 60.0

    companion object {
        private fun sampleBedtime(context: Context, today: LocalDate, zone: ZoneId): Bedtime {
            val logged = GooseStoreGateway.readBiohackStore(context, "the sleep page") {
                it.metabolicLog(today.toString())?.bedtimeEpochSec
            }.orNull()
            return CoreBedtime.read(today, zone, logged, planned = null)
                ?: Bedtime.withoutNights(today, zone, logged, planned = null)
        }

        /** Blocking; off the main thread only. */
        suspend fun read(
            context: Context,
            today: LocalDate,
            zone: ZoneId,
            now: Instant,
            sampleTarget: SleepTarget = SleepTarget.Peak,
            readTonightNeed: (suspend () -> TonightNeed?)? = null,
        ): SleepTonight {
            val sampleAtStart = isSamplePlannerMode(context)
            // First the need, because the bedtime is made with the one that is stored. One that could not be read changes nothing.
            val need = if (readTonightNeed != null) readTonightNeed() else TrendsAndPhysiologyStore.readTonightNeed()
            val sample = sampleAtStart || isSamplePlannerMode(context)
            if (!sample && need != null) {
                GooseSleepPlannerLogic.syncTonight(context, need)
            }
            CoreRead.open(context)
            // An average of 14 days and one of 90 rest on as many nights as the core asks for a debt and for a need.
            val nightsForDebt = SleepSpan.meanOf("sleep_debt", emptyList(), today.minusDays(13), today).needed
            val nightsForNeed = SleepSpan.meanOf("sleep_need", emptyList(), today.minusDays(89), today).needed
            val asleepMinutes = CoreRead.day(today.toString())?.sleepMinutes?.takeIf { it.isFinite() && it > 0 }
            val nightsRecorded = CoreRead.nightsRecorded(today.toString())
            if (sample || isSamplePlannerMode(context)) {
                val bed = sampleBedtime(context, today, zone)
                return SleepTonight(
                    bed = bed,
                    wake = SleepWake.afterMinute(bed.epochSec, SAMPLE_PLANNER_WAKE_MINUTE, zone),
                    target = sampleTarget,
                    need = need,
                    nightsForDebt = nightsForDebt,
                    nightsForNeed = nightsForNeed,
                    rings = null,
                    isPhoneAlarmOn = false,
                    asleepMinutes = asleepMinutes,
                    nightsRecorded = nightsRecorded,
                )
            }
            val alarm = SmartAlarmStore.from(context)
            val bed = tonightsBedtime(context, today, zone)
            val rings = if (!alarm.enabled || !SmartAlarmScheduler.canScheduleExact(context)) null
            else SmartAlarmScheduler.nextDeadline(GregorianCalendar.from(now.atZone(zone)), alarm.weekdays, alarm.windowMinutes, targetForDay = alarm::targetFor)
            return SleepTonight(
                bed = bed,
                wake = SleepWake.after(bed.epochSec, alarm, zone),
                target = SleepTarget.of(WindDownStore.from(context).tierPercent),
                need = need,
                nightsForDebt = nightsForDebt,
                nightsForNeed = nightsForNeed,
                rings = rings?.let { it.timeInMillis / 1_000 },
                isPhoneAlarmOn = alarm.enabled,
                asleepMinutes = asleepMinutes,
                nightsRecorded = nightsRecorded,
            )
        }
    }
}

/** What is left of the caffeine over the evening and the night. */
internal data class SleepCaffeine(
    /** The bedtime it is worked out for. */
    val bed: Long,
    /** Nothing when none of it is on the plot. */
    val curve: GooseLevelCurve?,
    val atBed: GooseShown,
    val note: String?,
    val noteTone: GooseTone,
    val track: GooseTrack,
    /** What may be left at bed, in mg. */
    val limit: Double?,
    /** When it falls under the limit. */
    val clearAt: Long?,
    val isOnBoard: Boolean,
) {
    companion object {
        val ID: String = ClinicalCatalog.CAFFEINE.id

        /** From 6 hours before bed to 9 after it. */
        fun plot(bed: Long): Pair<Long, Long> = bed - 6 * 3_600L to bed + 9 * 3_600L

        /** From the day that Journal reads, so both pages have the same levels. */
        suspend fun read(context: Context, today: LocalDate, zone: ZoneId): SleepCaffeine {
            val day = JournalDay.read(context, today, zone)
            val (start, end) = plot(day.bed)
            val level = JournalLevels.read(context, day, from = today, ids = listOf(ID), to = today.plusDays(1))[ID]
                ?.let { level -> TodayLevels.Level(level.id, level.curve.copy(points = level.curve.points.filter { it.at in start..end }), level.limit) }
            val item = day.substances.onBoard.firstOrNull { TodayLevels.canonical(it.compoundId) == ID }
            val limit = TodayLevels.limit(day.spec(ID))
            val mg = day.base.core.caffeineAtBedtimeMg
            val shown = when {
                !mg.isFinite() -> GooseShown.Missing(GooseMissing.NotLoaded)
                mg <= 0.0 && day.base.core.caffeineActiveNowMg <= 0.0 -> GooseShown.Missing(GooseMissing.NotLogged)
                else -> GooseShown.Value(GooseFormatter.level(mg, DoseUnit.MG))
            }
            val isAbove = limit != null && mg > limit
            // A level that some doses are missing from says so before anything else, as on Today.
            val leftOut = item?.dosesLeftOut?.text
            val isKnown = shown is GooseShown.Value
            return SleepCaffeine(
                bed = day.bed, curve = level?.takeIf(JournalLevels::isOnPlot)?.curve, atBed = shown,
                note = if (isKnown) leftOut ?: limit?.let { GooseFormatter.againstLimit(GooseFormatter.amount(it, DoseUnit.MG), isAbove) } else null,
                noteTone = if (isKnown && (isAbove || leftOut != null)) GooseTone.Middle else GooseTone.None,
                track = TodayScale.track(TodayScale.CaffeineAtBed, marker = mg.takeIf { isKnown }, band = limit?.let { TodayScale.CaffeineAtBed.start..it }),
                limit = limit, clearAt = item?.clearBelowEpochSec, isOnBoard = item != null,
            )
        }
    }
}

// Which of the formatter's words belongs to what the core answered about tonight. No number is made here.

/** One part of what tonight needs, as its row shows it. */
internal class SleepNeedPart(val title: String, val detail: String?, val shown: GooseShown)

/** The parts add up to the last one. */
internal fun SleepWords.parts(need: TonightNeed, nightsForDebt: Int, nightsForNeed: Int): List<SleepNeedPart> {
    fun length(minutes: Int): GooseShown = GooseShown.Value(GooseFormatter.duration(minutes.toDouble()))
    return listOf(
        SleepNeedPart(
            "Your own need",
            if (need.baseIsDefault && nightsForNeed > 0) GooseFormatter.defaultNeed(need.baseMinutes.toDouble(), nightsForNeed) else "Before anything is added",
            length(need.baseMinutes),
        ),
        SleepNeedPart("Added for strain", null, need.strainMinutes?.let(::length) ?: GooseShown.Missing(GooseMissing.NotMeasured)),
        SleepNeedPart(
            "Added for sleep debt", need.debtMinutes?.let { if (it > 0) "A third of it, 45 min at most" else "Too little to pay back" },
            need.debtMinutes?.let(::length)
                ?: GooseShown.Missing(if (nightsForDebt > 0) GooseMissing.TooFewNights(need.nights, nightsForDebt) else GooseMissing.NotMeasured),
        ),
        SleepNeedPart("Taken off for naps", if (need.napMinutes > 0) "Today's naps" else "None today", length(need.napMinutes)),
        SleepNeedPart("Tonight's need", "All of these together", length(need.totalMinutes)),
    )
}

/** What wakes the user, in one row. */
internal class SleepAlarmRow(val value: String?, val detail: String?, val tone: GooseTone = GooseTone.None)

/**
 * It never says that something rings when nothing does. [phoneLine] is the line about all of Goose's alarms, and [strap] what the strap
 * says. An alarm of another morning than the planned one stands under its own date.
 */
internal fun SleepWords.alarm(tonight: SleepTonight, strap: StrapAlarmShown, phoneLine: String, zone: ZoneId, today: LocalDate): SleepAlarmRow = when {
    tonight.isPhoneAlarmOn && tonight.rings == null -> SleepAlarmRow(null, phoneLine, GooseTone.Middle)
    tonight.rings != null -> {
        fun day(moment: Long) = Instant.ofEpochSecond(moment).atZone(zone).toLocalDate()
        val isThisMorning = day(tonight.rings) == day(tonight.wake.at)
        SleepAlarmRow(
            GooseFormatter.dateTime(tonight.rings, zone, today), if (isThisMorning) phoneLine else GooseFormatter.nothingRings(tonight.wake.minute),
            if (strap.text.needsLook) GooseTone.Middle else GooseTone.None,
        )
    }
    strap.isOff -> SleepAlarmRow(strap.text.value, GooseFormatter.nothingRings(tonight.wake.minute))
    else -> SleepAlarmRow(strap.text.value, strap.text.line, if (strap.text.needsLook) GooseTone.Middle else GooseTone.None)
}
