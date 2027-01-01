package com.noop.ui.recovery

import android.content.Context
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.SkinTempDisplay
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.nights
import com.noop.biohack.format.nightsScored
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreHistoryRebuild
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreUsualRange
import com.noop.core.ReadResult
import com.noop.data.CoreChargeDriversOutput
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.ReadContext
import com.noop.ui.designsystem.components.GooseBeat
import com.noop.ui.today.GooseCalibrationStatus
import com.noop.ui.trends.GooseBaselines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

// What the Recovery page reads. Every number comes from the core, and a read that failed is never "nothing stored".

internal sealed interface RecoveryRead<out Answer> {
    data object Loading : RecoveryRead<Nothing>
    data object NotLoaded : RecoveryRead<Nothing>
    data class Done<out Answer>(val value: Answer) : RecoveryRead<Answer>

    val answer: Answer? get() = valueOrNull()

    companion object {
        /** A projection may span several typed calls. Discard it if the store or the profile changed between them. */
        suspend fun <Answer> at(clock: ReadContext, revision: Long, read: suspend () -> Answer): RecoveryRead<Answer> =
            withContext(clock.element()) {
                of {
                    val scope = CoreReaderState.readerScopeSnapshot()
                    if (scope.revision != revision) throw NotRead("revision changed")
                    val answer = read()
                    if (CoreReaderState.readerScopeSnapshot() != scope) throw NotRead("reader changed")
                    answer
                }
            }

        /** [read] on the IO thread, and [NotLoaded] when any part of it could not be read. */
        suspend fun <Answer> of(read: suspend () -> Answer): RecoveryRead<Answer> = withContext(Dispatchers.IO) {
            try {
                Done(read())
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (_: Exception) {
                NotLoaded
            }
        }
    }
}

/** Non-re-narrowing read extraction so K2 FIR / Compose IR never intersects [RecoveryRead] with `Nothing` (`java/lang/Void`). */
internal fun <T> RecoveryRead<T>.valueOrNull(): T? = when (this) {
    is RecoveryRead.Done -> value
    RecoveryRead.Loading, RecoveryRead.NotLoaded -> null
}

private class NotRead(op: String) : Exception(op)

private fun <Answer> ReadResult<Answer>.optionalOrNotRead(op: String): Answer? = when (this) {
    is ReadResult.Ready -> value
    ReadResult.Missing -> null
    is ReadResult.Failed -> throw NotRead(op)
}

private fun <Answer> ReadResult<Answer>.requireOrNotRead(op: String): Answer = when (this) {
    is ReadResult.Ready -> value
    ReadResult.Missing, is ReadResult.Failed -> throw NotRead(op)
}

/** The average of one range of nights, as the core takes it. */
internal data class RecoverySpan(
    val mean: GooseBaselines.CoreMean,
    /** The nights in it, the imported ones that are not, and the rest and sick days left out. */
    val averaged: Int,
    val importedBeside: Int,
    val leftOut: Int,
)

/** One day of the page: its own row and night, and the scores of the nights before it. */
internal data class RecoveryDay(
    val date: LocalDate,
    /** Nothing when nothing is stored for the day. */
    val row: CoreRead.Day? = null,
    val night: CoreRead.NightOfDay = CoreRead.NightOfDay(null, null),
    val beats: List<GooseBeat> = emptyList(),
    /** Nothing while the nights of the user are not there yet. */
    val calibration: GooseCalibrationStatus? = null,
    val isBeingWorkedOut: Boolean = false,
    val rebuild: CoreHistoryRebuild.Rebuild? = null,
    /** How each night was scored, or why it was not. */
    val scored: Map<LocalDate, ChargeProvenance> = emptyMap(),
    /** The stored scores, the last [HISTORY_DAYS] days. */
    val scores: Map<LocalDate, CoreRead.Point> = emptyMap(),
    /** The rest and sick days, which no average takes in. */
    val leftOut: Set<String> = emptySet(),
    /** The average of the seven days before. */
    val weekBefore: GooseBaselines.CoreMean = GooseBaselines.CoreMean(null),
    val spans: Map<Int, RecoverySpan> = emptyMap(),
) {
    /** A night that can still change has none, and a baseline of too few nights carries none, whatever is stored. */
    val score: Double?
        get() = when {
            !isSettled -> null
            calibration == null -> row?.charge?.takeIf(Double::isFinite)
            else -> calibration.displayedRecoveryPct(row?.charge)
        }
    val isSettled: Boolean get() = row?.sleepSettled != false && night.night?.settled != false

    /** The hours a night without sleep times is drawn with: 22:00 to 07:00. */
    fun hours(zone: ZoneId): LongRange {
        val slept = night.night
        if (slept != null && slept.endTs > slept.startTs) return slept.startTs..slept.endTs
        return at(date.minusDays(1), 22, zone)..at(date, 7, zone)
    }

    /** The score the page shows for a night of the plot. Nights before a baseline was there have none. */
    fun scoreOf(day: LocalDate): Double? {
        if (day == date) return score
        if (RecoveryWords.isCalibrating(scored[day]?.reason)) return null
        return scores[day]?.takeIf { !it.isOpen }?.value?.takeIf(Double::isFinite)
    }

    companion object {
        val RANGES = listOf(7, 14, 30, 90)
        const val HISTORY_DAYS = 98L

        private fun at(day: LocalDate, hour: Int, zone: ZoneId): Long = day.atTime(LocalTime.of(hour, 0)).atZone(zone).toEpochSecond()

        /** [calibration] is worked out from the nights the app holds, and is nothing while it holds none and the core has some. */
        suspend fun read(context: Context, date: LocalDate, calibration: (LocalDate) -> GooseCalibrationStatus?): RecoveryDay {
            CoreRead.open(context)
            if (!TrendsAndPhysiologyStore.isCoreAvailable) throw NotRead("open")
            val iso = date.toString()
            val first = date.minusDays(HISTORY_DAYS - 1)
            val row = CoreRead.dayResult(iso).optionalOrNotRead("read.day")
            val night = CoreRead.nightOfDayResult(iso).requireOrNotRead("read.nightOfDay")
            val beats = night.night?.let { slept ->
                CoreRead.heartRateResult(slept.startTs, slept.endTs).requireOrNotRead("read.heartRate")
            }.orEmpty()
            val recorded = CoreRead.nightsRecordedResult(iso).optionalOrNotRead("read.nightsRecorded")
            val leftOut = CoreRead.daysLeftOutResult(first.toString(), iso).requireOrNotRead("read.daysLeftOut")
            val scored = CoreChargeProvenance.forRangeResult(first.toString(), iso)
                .requireOrNotRead("read.chargeProvenanceRange").associateBy { LocalDate.parse(it.day) }
            val scores = CoreRead.seriesResult(CoreRead.Metric.Charge, first.toString(), iso)
                .requireOrNotRead("read.series").associateBy { LocalDate.parse(it.day) }
            val day = RecoveryDay(
                date = date, row = row, night = night, beats = beats.map { GooseBeat(it.ts, it.bpm) },
                calibration = calibration(date).takeUnless { it?.validNights == 0 && (recorded ?: 0) > 1 },
                isBeingWorkedOut = CoreRead.isBeingWorkedOutResult(iso).requireOrNotRead("read.scores"),
                rebuild = CoreHistoryRebuild.readResult().optionalOrNotRead("read.historyRebuild"),
                scored = scored, scores = scores, leftOut = leftOut,
            )
            val before = (1L..7L).map { date.minusDays(it) }.mapNotNull { night -> day.scoreOf(night)?.let { night to it } }
            return day.copy(
                weekBefore = weekMean(CoreRead.Metric.Charge.key, before, date),
                spans = RANGES.associateWith { day.span(it) },
            )
        }

        /** The core's average of the seven days before [date], and how many of them it needs. */
        fun weekMean(key: String, values: List<Pair<LocalDate, Double>>, date: LocalDate): GooseBaselines.CoreMean {
            val mean = GooseBaselines.mean(key, values, date.minusDays(7), date.minusDays(1))
            return if (mean.needed > 0) mean else mean.copy(needed = GooseBaselines.weekNeeded(date) ?: 0)
        }
    }

    /** With nights of two kinds the average is of those Goose scored, and the others are counted. */
    private fun span(count: Int): RecoverySpan {
        val from = date.minusDays(count - 1L)
        val all = (0L until count).map { from.plusDays(it) }.mapNotNull { night -> scoreOf(night)?.let { night to it } }
        val compared = all.filter { (night, _) -> night.toString() !in leftOut }
        val (imported, own) = compared.partition { (night, _) -> sourceOf(night) == "imported" }
        val averaged = if (own.isEmpty()) imported else own
        val mean = GooseBaselines.mean(CoreRead.Metric.Charge.key, averaged, from, date)
        return RecoverySpan(
            // The rule of how many nights a range needs is the core's, asked also when there is none to average.
            mean = if (mean.needed > 0) mean else mean.copy(
                needed = GooseBaselines.mean(CoreRead.Metric.Charge.key, listOf(date to 0.0), from, date).needed,
            ),
            averaged = averaged.size, importedBeside = if (own.isEmpty()) 0 else imported.size, leftOut = all.size - compared.size,
        )
    }

    private fun sourceOf(day: LocalDate): String? = if (day == date) row?.chargeSource else scores[day]?.source
}

/** `7 nights scored, average 72%`, and what the average leaves out. */
internal fun RecoverySpan.lines(): List<String> {
    if (mean.notLoaded) return listOf(GooseMissing.NotLoaded.text)
    val isMixed = importedBeside > 0
    val average = mean.mean
    val words = when {
        average != null && isMixed -> listOf(GooseFormatter.nights(averaged, GooseFormatter.percent(average), importedBeside))
        average != null -> listOf(GooseFormatter.nightsScored(averaged, average))
        mean.needed <= 0 -> listOf(GooseMissing.NotLoaded.text)
        else -> listOfNotNull(
            GooseMissing.TooFewNights(averaged, mean.needed).text,
            if (isMixed) GooseFormatter.nights(0, GooseFormatter.percent(0.0), importedBeside) else null,
        )
    }
    return words + listOfNotNull(GooseFormatter.restOrSickLeftOut(leftOut))
}

/** What the core says about what moved the score of one day, and what is usual for each part of it. */
internal data class RecoveryScoring(
    /** Nothing for a day without a score. */
    val drivers: CoreChargeDriversOutput? = null,
    val usual: Map<RecoveryPart, Usual> = emptyMap(),
    /** The sleep that night needed, in minutes. */
    val sleepNeeded: Double? = null,
    val bloodOxygen: CoreUsualRange.Range? = null,
) {
    data class Usual(
        /** Nothing where the core has no range of this part to give. */
        val range: CoreUsualRange.Range?,
        /** The average of the seven days before, or nothing when too few of them have a reading. */
        val before: Double?,
        /** The six nights before, the newest first. */
        val earlier: List<Double>,
    )

    companion object {
        suspend fun read(context: Context, date: LocalDate): RecoveryScoring {
            CoreRead.open(context)
            if (!TrendsAndPhysiologyStore.isCoreAvailable) throw NotRead("open")
            val iso = date.toString()
            val drivers = CoreChargeDrivers.forDayResult(iso).optionalOrNotRead("charge.drivers")
            val ranges = CoreUsualRange.forDayResult(iso).optionalOrNotRead("read.usualRange")
            val need = CoreSleepDebt.answerResult(day = date).optionalOrNotRead("sleep.debt")?.needMin?.takeIf { it.isFinite() && it > 0 }
            val usual = RecoveryPart.entries.associateWith { part ->
                val before = CoreRead.seriesResult(part.metric, date.minusDays(7).toString(), date.minusDays(1).toString())
                    .requireOrNotRead("read.series")
                    .filter { !it.isOpen && it.value.isFinite() && part.isOfThisKind(it.value) }.map { LocalDate.parse(it.day) to it.value }
                val mean = RecoveryDay.weekMean(part.metric.key, before, date)
                if (mean.notLoaded) throw NotRead("metric.detailInsights")
                val range = part.rangeKey?.let { ranges?.byKey?.get(it) }
                Usual(
                    // An import holds the temperature of the skin itself, which is no difference from usual.
                    range = range.takeUnless { it is CoreUsualRange.Range.Own && !part.isOfThisKind(it.high) },
                    before = mean.mean,
                    earlier = before.sortedByDescending { it.first }.take(6).map { it.second },
                )
            }
            return RecoveryScoring(drivers, usual, need, bloodOxygen = ranges?.byKey?.get("spo2"))
        }
    }
}

private fun RecoveryPart.isOfThisKind(value: Double): Boolean =
    this != RecoveryPart.Skin || SkinTempDisplay.kind(value) == SkinTempDisplay.Kind.DEVIATION
