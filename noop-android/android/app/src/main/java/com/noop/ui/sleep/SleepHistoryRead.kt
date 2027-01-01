package com.noop.ui.sleep

import android.content.Context
import com.noop.biohack.Bedtime
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.need
import com.noop.biohack.pk.GooseSeriesStats
import com.noop.core.CoreBedtime
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreSleepProvenance
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.ui.designsystem.components.GooseGuide
import com.noop.ui.designsystem.components.GooseNight
import com.noop.ui.designsystem.components.GooseNightStageKind
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.trends.GooseBaselines
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The nights up to one day, for the page of them all. The twin of `SleepHistoryRead.swift`. */
internal data class SleepHistoryRead(
    /** Every day of the last [DAYS], from the oldest to the newest. */
    val nights: List<Night>,
    /** What the nights of each of [RANGES] come to. */
    val spans: Map<Int, Span>,
    /** What a night needs, in minutes. */
    val needed: Double?,
    val debt: CoreSleepDebt.Answer,
    /** The night of the last day, when its hours are known. */
    val last: CoreRead.Night?,
    /** Minutes after midnight, and how many nights with their hours there are, of how many a usual time needs. */
    val usualBed: Int?,
    val usualUp: Int?,
    val nightsWithHours: Int,
    val nightsForUsual: Int,
    /** How alike the last seven nights were, from 0 to 100. */
    val consistency: Double?,
    val recorded: Int,
    val firstNight: LocalDate?,
    val ranges: SleepRanges? = null,
) {
    /** One day of the calendar, with its night or without one. */
    data class Night(
        val day: LocalDate,
        /** Minutes. Nothing for a day without a night. */
        val asleep: Double?,
        /** The share of what was needed, in percent. */
        val performance: Double?,
        /** The night is still arriving, so nothing of it is final. */
        val isOpen: Boolean = false,
        val isImported: Boolean = false,
        val isBeingWorkedOut: Boolean = false,
    )

    /** A mean, and the nights that have the value. */
    data class Held(val mean: GooseBaselines.CoreMean, val nights: Int)

    data class Span(val asleep: SleepSpan, val stages: Map<GooseNightStageKind, Held>, val performance: Held)

    companion object {
        val RANGES = listOf(7, 30, 90)
        const val DAYS = 90

        /** A usual time is the middle of this many nights, as `CoreBedtime.nights` has it. */
        private const val USUAL_NIGHTS = 14

        /** Blocking; off the main thread only. */
        suspend fun read(context: Context, day: LocalDate, deviceId: String, zone: ZoneId): SleepHistoryRead {
            CoreRead.open(context)
            if (!TrendsAndPhysiologyStore.isCoreAvailable) throw SleepNotRead("open")
            val iso = day.toString()
            val first = day.minusDays(DAYS - 1L)
            val leftOut = asked("read.daysLeftOut") { CoreRead.daysLeftOut(first.toString(), iso) }.orNotRead("read.daysLeftOut")
            val asleep = series(CoreRead.Metric.SleepMinutes, first.toString(), iso)
            val scored = series(CoreRead.Metric.Rest, first.toString(), iso)
            val nights = (0L until DAYS).map { night(first.plusDays(it), asleep, scored) }
            val stages = SleepNightBefore.minutes(first, day, deviceId, zone)
            val debt = asked("sleep.debt") { CoreSleepDebt.answer(day = day) }.orNotRead("sleep.debt")
            val hours = asked("read.nights") {
                CoreRead.nights(first.atStartOfDay(zone).toEpochSecond(), day.plusDays(1).atStartOfDay(zone).toEpochSecond())
            }.filter { it.dayIso <= iso }.sortedBy { it.startTs }
            // The iPhone's two usual times are `CoreBedtime`'s. Its bedtime comes over the bridge, and its rule for the time up does not.
            val bed = CoreBedtime.read(day, zone, logged = null, planned = null).orNotRead("sleep.bedtime")
            val enough = SleepSpan.meanOf("usual_time", emptyList(), day.minusDays(USUAL_NIGHTS - 1L), day).needed
            val ups = hours.takeLast(USUAL_NIGHTS).map { minuteOfDay(it.endTs, zone) }
            return SleepHistoryRead(
                nights = nights, spans = RANGES.associateWith { span(it, day, nights, leftOut, stages) },
                needed = debt.needMin.takeIf { it.isFinite() && it > 0 }, debt = debt,
                last = asked("read.nightOfDay") { CoreRead.nightOfDay(iso) }.orNotRead("read.nightOfDay").night,
                usualBed = minuteOfDay(bed.epochSec, zone).takeIf { bed.source == Bedtime.Source.Usual },
                usualUp = if (enough > 0 && ups.size >= enough) GooseSeriesStats.circularClockMean(ups)?.meanMinute else null,
                nightsWithHours = hours.size, nightsForUsual = enough,
                consistency = asked("read.sleepRegularity") { CoreSleepProvenance.regularityForDay(iso) }?.sri?.takeIf(Double::isFinite),
                recorded = asked("read.nightsRecorded") { CoreRead.nightsRecorded(iso) }.orNotRead("read.nightsRecorded"),
                firstNight = all(context, day).lastOrNull()?.day, ranges = SleepRanges.read(day),
            )
        }

        /** Every night of the store up to [day], the newest first. Blocking; off the main thread only. */
        suspend fun all(context: Context, day: LocalDate): List<Night> {
            CoreRead.open(context)
            if (!TrendsAndPhysiologyStore.isCoreAvailable) throw SleepNotRead("open")
            val asleep = series(CoreRead.Metric.SleepMinutes, "0001-01-01", day.toString())
            val scored = series(CoreRead.Metric.Rest, "0001-01-01", day.toString())
            return asleep.keys.sortedDescending().map { night(it, asleep, scored) }
        }

        private fun series(metric: CoreRead.Metric, from: String, to: String): Map<LocalDate, CoreRead.Point> =
            asked("read.series") { CoreRead.series(metric, from, to) }.associateBy { LocalDate.parse(it.day) }

        private fun night(day: LocalDate, asleep: Map<LocalDate, CoreRead.Point>, scored: Map<LocalDate, CoreRead.Point>): Night {
            val slept = asleep[day]
            val score = scored[day]
            return Night(
                day, slept?.value?.takeIf(Double::isFinite), score?.value?.takeIf(Double::isFinite),
                isOpen = slept?.isOpen == true || score?.isOpen == true, isImported = score?.source == "imported",
                isBeingWorkedOut = score?.isBeingWorkedOut == true,
            )
        }

        private fun span(count: Int, day: LocalDate, all: List<Night>, leftOut: Set<String>, stages: Map<GooseNightStageKind, List<Pair<LocalDate, Double>>>): Span {
            val from = day.minusDays(count - 1L)
            val closed = all.takeLast(count).filter { !it.isOpen && it.asleep != null }
            val compared = closed.filter { it.day.toString() !in leftOut }.associateBy { it.day }
            fun held(key: String, values: List<Pair<LocalDate, Double>>) = Held(SleepSpan.meanOf(key, values, from, day), values.size)
            return Span(
                asleep = SleepSpan.of(closed.mapNotNull { night -> night.asleep?.let { night.day to it } }, leftOut, from, day) { compared[it]?.isImported == true },
                stages = stages.mapValues { (_, values) -> held("sleep_stage", values.filter { it.first in compared }) },
                performance = held(CoreRead.Metric.Rest.key, compared.values.mapNotNull { night -> night.performance?.let { night.day to it } }),
            )
        }

        private fun minuteOfDay(moment: Long, zone: ZoneId): Int = Instant.ofEpochSecond(moment).atZone(zone).toLocalTime().toSecondOfDay() / 60
    }
}

// Which of the formatter's words belongs to what the core answered about the nights. No number is made here.

internal fun SleepWords.shown(night: SleepHistoryRead.Night): GooseShown = when {
    night.isOpen -> GooseShown.Missing(GooseMissing.Settling)
    night.asleep != null -> GooseShown.Value(GooseFormatter.duration(night.asleep))
    else -> GooseShown.Missing(if (night.isBeingWorkedOut) GooseMissing.BeingWorkedOut else GooseMissing.NoSleep)
}

/** The columns of the last [count] days and the line of what was needed, on one scale. */
internal fun SleepWords.columns(read: SleepHistoryRead, count: Int): Pair<List<GooseNight>, List<GooseGuide>> {
    val nights = read.nights.takeLast(count)
    val top = maxOf(SleepWords.PLOT_MINUTES, nights.mapNotNull { it.asleep }.maxOrNull() ?: 0.0, read.needed ?: 0.0)
    return nights.map { GooseNight(it.day, shown(it), height = (it.asleep ?: 0.0) / top) } to
        listOfNotNull(read.needed?.let { GooseGuide(at = (it / top).toFloat(), label = GooseFormatter.need(it)) })
}

/** The average of one row, by the core's rule of how many nights a range needs. */
internal fun SleepWords.average(held: SleepHistoryRead.Held, words: (Double) -> GooseReadout): GooseShown {
    val mean = held.mean.mean
    return when {
        mean != null -> GooseShown.Value(words(mean))
        held.mean.notLoaded || held.mean.needed <= 0 -> GooseShown.Missing(GooseMissing.NotLoaded)
        else -> GooseShown.Missing(GooseMissing.TooFewNights(held.nights, held.mean.needed))
    }
}

/** What is owed, 0 for nothing. Null when there is no figure: the core's own words say why, [CoreSleepDebt.Answer.headline]. */
internal fun SleepWords.debt(answer: CoreSleepDebt.Answer): GooseShown? = answer.ledger?.let { ledger ->
    GooseShown.Value(GooseFormatter.duration(if (ledger.isDebt && !ledger.onTarget) -ledger.balanceMin else 0.0))
}
