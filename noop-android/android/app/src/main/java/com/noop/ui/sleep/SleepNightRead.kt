package com.noop.ui.sleep

import android.content.Context
import com.noop.analytics.SleepProvenance
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseValueSource
import com.noop.biohack.format.lengthDifference
import com.noop.biohack.format.need
import com.noop.biohack.format.nights
import com.noop.biohack.format.stage
import com.noop.biohack.format.lengthRange
import com.noop.core.CoreUsualRange
import com.noop.biohack.format.thisNight
import com.noop.biohack.format.thisNightHasNone
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreDailyRows
import com.noop.core.CoreHistoryRebuild
import com.noop.core.CoreRead
import com.noop.core.CoreRequestScope
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreStoredInputs
import com.noop.core.ReadResult
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.ui.designsystem.components.GooseBeat
import com.noop.ui.designsystem.components.GooseGuide
import com.noop.ui.designsystem.components.GooseNight
import com.noop.ui.designsystem.components.GooseNightStageKind
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseTrack
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.recovery.RecoveryWords
import com.noop.ui.trends.GooseBaselines
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

// What the page of a night reads, and which of the formatter's words belongs to each answer. Every number comes from the core, and a
// read that failed is never "nothing stored". The twin of `SleepNightRead.swift`.

internal class SleepNotRead(op: String) : Exception(op)

private fun <Answer> ReadResult<Answer>.optionalOrSleepNotRead(op: String): Answer? = when (this) {
    is ReadResult.Ready -> value
    ReadResult.Missing -> null
    is ReadResult.Failed -> throw SleepNotRead(op)
}

private fun <Answer> ReadResult<Answer>.requireOrSleepNotRead(op: String): Answer = when (this) {
    is ReadResult.Ready -> value
    ReadResult.Missing, is ReadResult.Failed -> throw SleepNotRead(op)
}

/** Per-invocation request-scoped adapter for sibling package callers (`SleepHistoryRead`). */
internal inline fun <Answer> asked(op: String, read: () -> Answer): Answer {
    val scope = CoreRequestScope.begin(op)
    val answer = try {
        read()
    } catch (t: Throwable) {
        CoreRequestScope.end(scope)
        throw t
    }
    if (CoreRequestScope.end(scope) != null) throw SleepNotRead(op)
    return answer
}

internal fun <Answer : Any> Answer?.orNotRead(op: String): Answer = this ?: throw SleepNotRead(op)

/** The average time asleep of one range of nights, as the core takes it. */
internal data class SleepSpan(
    val mean: GooseBaselines.CoreMean,
    /** The nights in it, the imported ones that are not, and the rest and sick days left out. */
    val averaged: Int,
    val importedBeside: Int,
    val leftOut: Int,
) {
    companion object {
        /**
         * The span of [nights], the minutes of every closed night from [from] to [to]. With nights of two kinds the average is of those
         * Goose scored, and the others are counted.
         */
        fun of(nights: List<Pair<LocalDate, Double>>, leftOut: Set<String>, from: LocalDate, to: LocalDate, isImported: (LocalDate) -> Boolean): SleepSpan {
            val compared = nights.filter { (night, _) -> night.toString() !in leftOut }
            val (imported, own) = compared.partition { (night, _) -> isImported(night) }
            val averaged = if (own.isEmpty()) imported else own
            return SleepSpan(
                mean = meanOf(CoreRead.Metric.SleepMinutes.key, averaged, from, to), averaged = averaged.size,
                importedBeside = if (own.isEmpty()) 0 else imported.size, leftOut = nights.size - compared.size,
            )
        }

        /** The core's mean, and how many nights a range needs, which is the core's to say also when there is none to average. */
        fun meanOf(key: String, values: List<Pair<LocalDate, Double>>, from: LocalDate, to: LocalDate): GooseBaselines.CoreMean {
            val mean = GooseBaselines.mean(key, values, from, to)
            return if (mean.needed > 0) mean else mean.copy(needed = GooseBaselines.mean(key, listOf(to to 0.0), from, to).needed)
        }
    }
}

/** One day of the page: its own row and night, and the time asleep of the nights before it. */
internal data class SleepNightDay(
    val date: LocalDate,
    /** Nothing when nothing is stored for the day. */
    val row: CoreRead.Day? = null,
    val night: CoreRead.NightOfDay = CoreRead.NightOfDay(null, null),
    val beats: List<GooseBeat> = emptyList(),
    val nightsRecorded: Int = 0,
    /** The scorer's own code for a missing score, `ChargeProvenance.reason`. */
    val reason: String? = null,
    /** What this night needed, in minutes. */
    val needed: Double? = null,
    val isBeingWorkedOut: Boolean = false,
    val rebuild: CoreHistoryRebuild.Rebuild? = null,
    /** The minutes asleep and the sleep performance of the last [HISTORY_DAYS] days. */
    val asleep: Map<LocalDate, CoreRead.Point> = emptyMap(),
    val performance: Map<LocalDate, CoreRead.Point> = emptyMap(),
    /** The rest and sick days, which no average takes in. */
    val leftOut: Set<String> = emptySet(),
    val spans: Map<Int, SleepSpan> = emptyMap(),
) {
    val isOpen: Boolean get() = row?.sleepSettled == false || night.night?.settled == false
    val minutesAsleep: Double? get() = (night.figures?.asleepMinutes ?: row?.sleepMinutes)?.takeIf { it.isFinite() && it > 0 }

    /** What the page shows for a night of the plot. An open night has none yet. */
    fun asleepOn(day: LocalDate): Double? =
        if (day == date) minutesAsleep.takeIf { !isOpen } else asleep[day]?.takeIf { !it.isOpen }?.value?.takeIf(Double::isFinite)

    companion object {
        val RANGES = listOf(7, 14, 30, 90)
        const val HISTORY_DAYS = 98L

        suspend fun read(context: Context, date: LocalDate): SleepNightDay {
            CoreRead.open(context)
            if (!TrendsAndPhysiologyStore.isCoreAvailable) throw SleepNotRead("open")
            val iso = date.toString()
            val first = date.minusDays(HISTORY_DAYS - 1).toString()
            val night = CoreRead.nightOfDayResult(iso).requireOrSleepNotRead("read.nightOfDay")
            fun series(metric: CoreRead.Metric) =
                CoreRead.seriesResult(metric, first, iso).requireOrSleepNotRead("read.series").associateBy { LocalDate.parse(it.day) }
            val day = SleepNightDay(
                date = date, row = CoreRead.dayResult(iso).optionalOrSleepNotRead("read.day"), night = night,
                beats = night.night?.let { slept ->
                    CoreRead.heartRateResult(slept.startTs, slept.endTs).requireOrSleepNotRead("read.heartRate")
                }.orEmpty().map { GooseBeat(it.ts, it.bpm) },
                nightsRecorded = CoreRead.nightsRecordedResult(iso).requireOrSleepNotRead("read.nightsRecorded"),
                reason = CoreChargeProvenance.forRangeResult(iso, iso)
                    .requireOrSleepNotRead("read.chargeProvenanceRange").firstOrNull { it.day == iso }?.reason,
                needed = CoreSleepDebt.answerResult(day = date).optionalOrSleepNotRead("sleep.debt")?.needMin?.takeIf { it.isFinite() && it > 0 },
                isBeingWorkedOut = CoreRead.isBeingWorkedOutResult(iso).requireOrSleepNotRead("read.scores"),
                rebuild = CoreHistoryRebuild.readResult().optionalOrSleepNotRead("read.historyRebuild"),
                asleep = series(CoreRead.Metric.SleepMinutes), performance = series(CoreRead.Metric.Rest),
                leftOut = CoreRead.daysLeftOutResult(first, iso).requireOrSleepNotRead("read.daysLeftOut"),
            )
            return day.copy(spans = RANGES.associateWith { day.span(it) })
        }
    }

    private fun span(count: Int): SleepSpan {
        val from = date.minusDays(count - 1L)
        val nights = (0L until count).map { from.plusDays(it) }.mapNotNull { night -> asleepOn(night)?.let { night to it } }
        return SleepSpan.of(nights, leftOut, from, date) { performance[it]?.source == "imported" }
    }
}

/** Only the measured range belongs in the stage band. Too few nights gives no band. */
internal data class SleepRanges(val stages: Map<GooseNightStageKind, GooseTrack.Band>, val performance: GooseTrack.Band?) {
    companion object {
        fun read(day: LocalDate): SleepRanges? = CoreUsualRange.forDay(day.toString())?.let(::from)

        fun from(ranges: CoreUsualRange.Ranges): SleepRanges {
            fun band(key: String): GooseTrack.Band? {
                val own = ranges.byKey[key] as? CoreUsualRange.Range.Own ?: return null
                if (!own.low.isFinite() || !own.high.isFinite() || own.high < maxOf(0.0, own.low)) return null
                return GooseTrack.Band(maxOf(0.0, own.low), own.high)
            }
            val stages = GooseNightStageKind.entries.mapNotNull { kind ->
                band(kind.name.lowercase())?.let { kind to it }
            }.toMap()
            return SleepRanges(stages, band("rest"))
        }
    }
}

/** What is held against the night: the stages of the nights before it, and how the strap recorded it. */
internal data class SleepNightBefore(
    val stages: Map<GooseNightStageKind, Before> = emptyMap(),
    /** Nothing for a night the strap did not record. */
    val recorded: SleepProvenance? = null,
    val naps: List<CoreRead.Nap> = emptyList(),
) {
    data class Before(
        /** The average of the seven days before, or nothing when too few of them have a night. */
        val week: Double?,
        /** The nights before, the newest first, six at most. */
        val earlier: List<Double>,
        val band: GooseTrack.Band? = null,
    )

    companion object {
        suspend fun read(context: Context, date: LocalDate, night: CoreRead.Night?, deviceId: String, zone: ZoneId): SleepNightBefore {
            CoreRead.open(context)
            if (!TrendsAndPhysiologyStore.isCoreAvailable) throw SleepNotRead("open")
            val from = date.minusDays(7)
            val to = date.minusDays(1)
            val ranges = SleepRanges.read(date)
            val excluded = CoreRead.daysLeftOut(from.toString(), to.toString())
            val stages = minutes(from, to, deviceId, zone).mapValues { (kind, nights) ->
                val eligible = nights.filter { excluded != null && it.first.toString() !in excluded }
                val mean = GooseBaselines.mean("sleep_stage", eligible, from, to)
                if (mean.notLoaded) throw SleepNotRead("metric.detailInsights")
                Before(week = mean.mean, band = ranges?.stages?.get(kind), earlier = nights.sortedByDescending { it.first }.take(6).map { it.second })
            }
            val ref = night?.nightRef
            return SleepNightBefore(
                stages,
                recorded = ref?.let { CoreRead.sleepProvenanceResult(it).optionalOrSleepNotRead("read.sleepProvenance") },
                naps = naps(date, zone),
            )
        }

        /** The minutes of each stage in every night from [from] to [to] that has them. */
        fun minutes(from: LocalDate, to: LocalDate, deviceId: String, zone: ZoneId): Map<GooseNightStageKind, List<Pair<LocalDate, Double>>> {
            val rows = CoreDailyRows.rowsResult(from.toString(), to.toString(), deviceId).requireOrSleepNotRead("read.dailyRows")
            val awake = awake(from, to, deviceId, zone)
            return GooseNightStageKind.entries.associateWith { kind ->
                when (kind) {
                    GooseNightStageKind.Awake -> awake.toList()
                    else -> rows.mapNotNull { row ->
                        val minutes = when (kind) {
                            GooseNightStageKind.Deep -> row.deepMin
                            GooseNightStageKind.Rem -> row.remMin
                            else -> row.lightMin
                        }
                        minutes?.takeIf(Double::isFinite)?.let { LocalDate.parse(row.day) to it }
                    }
                }
            }
        }

        /** Typed request-scoped nap read for the biological day, from its 04:00 to the next. */
        fun napsResult(date: LocalDate, zone: ZoneId): ReadResult<List<CoreRead.Nap>> {
            val window = BiologicalDayWindow.of(date, zone)
            return CoreRead.napsResult(window.startEpochSec, window.endEpochSec - 1)
        }

        /** The naps that began on the day, from its 04:00 to the next. */
        fun naps(date: LocalDate, zone: ZoneId): List<CoreRead.Nap> =
            napsResult(date, zone).requireOrSleepNotRead("read.naps")

        /** A day's row has no time awake: a stored total has it, and before that the night with its hours. */
        private fun awake(from: LocalDate, to: LocalDate, deviceId: String, zone: ZoneId): Map<LocalDate, Double> {
            val stored = listOf("my-whoop", deviceId).distinct().flatMap { id ->
                CoreStoredInputs.metricSeries(id, "awake_min", from.toString(), to.toString()).orEmpty()
            }.associate { LocalDate.parse(it.day) to it.value }
            val nights = CoreRead.nightsResult(
                from.minusDays(1).atStartOfDay(zone).toEpochSecond(),
                to.plusDays(1).atStartOfDay(zone).toEpochSecond(),
            ).requireOrSleepNotRead("read.nights").mapNotNull { night ->
                night.minutes?.get("wake")?.let { minutes -> night.dayIso.takeIf(String::isNotEmpty)?.let { LocalDate.parse(it) to minutes } }
            }.filter { (day, _) -> !day.isBefore(from) && !day.isAfter(to) }
            return stored + nights
        }
    }
}

/** Which of the formatter's words belongs to what the core answered about a night. No number is made here. */
internal object SleepWords {
    /** The order of the page's list, the same every day. */
    val LISTED = listOf(GooseNightStageKind.Deep, GooseNightStageKind.Rem, GooseNightStageKind.Light, GooseNightStageKind.Awake)

    /** The plot has ten hours, and more when a night was longer. */
    const val PLOT_MINUTES = 600.0

    // The figure

    /** The time asleep. What an open night has so far can still change, so it has none. */
    fun asleep(day: SleepNightDay): GooseShown = when {
        day.isOpen -> GooseShown.Missing(GooseMissing.Settling)
        else -> day.minutesAsleep?.let { GooseShown.Value(GooseFormatter.duration(it)) } ?: GooseShown.Missing(missing(day))
    }

    /** Why the day has no night. */
    fun missing(day: SleepNightDay): GooseMissing = when {
        RecoveryWords.why(day.reason) == GooseMissing.NotWorn -> GooseMissing.NotWorn
        day.isOpen -> GooseMissing.Settling
        day.nightsRecorded == 0 -> GooseMissing.NoNights
        else -> GooseMissing.NoSleep
    }

    fun performance(day: SleepNightDay): GooseShown = day.row?.rest?.takeIf(Double::isFinite)?.let { GooseShown.Value(GooseFormatter.percent(it)) }
        ?: GooseShown.Missing(if (day.isBeingWorkedOut || day.rebuild?.waits(day.date) == true) GooseMissing.BeingWorkedOut else GooseMissing.NotMeasured)

    /** The newest sleep performance before this day, with its own date. */
    fun lastPerformance(day: SleepNightDay): Pair<LocalDate, Double>? =
        day.performance.filter { (night, point) -> night.isBefore(day.date) && !point.isOpen && point.value.isFinite() }
            .maxByOrNull { it.key }?.let { it.key to it.value.value }

    // The nights

    /** The columns and the line of what the night needed, on one scale. */
    fun nights(day: SleepNightDay, count: Int): Pair<List<GooseNight>, List<GooseGuide>> {
        val days = (count - 1 downTo 0).map { day.date.minusDays(it.toLong()) }
        val top = maxOf(PLOT_MINUTES, days.mapNotNull(day::asleepOn).maxOrNull() ?: 0.0, day.needed ?: 0.0)
        val columns = days.map { night ->
            val minutes = day.asleepOn(night)
            // The column of the page's day is the figure over it.
            val shown = if (night == day.date) asleep(day)
            else minutes?.let { GooseShown.Value(GooseFormatter.duration(it)) } ?: GooseShown.Missing(
                if (day.rebuild?.waits(night) == true || day.performance[night]?.isBeingWorkedOut == true) GooseMissing.BeingWorkedOut else GooseMissing.NoSleep,
            )
            GooseNight(night, shown, height = (minutes ?: 0.0) / top)
        }
        return columns to listOfNotNull(day.needed?.let { GooseGuide(at = (it / top).toFloat(), label = GooseFormatter.need(it)) })
    }

    /** `7 nights scored, average 6h 59m`, and what the average leaves out. */
    fun summary(span: SleepSpan): List<String> {
        if (span.mean.notLoaded) return listOf(GooseMissing.NotLoaded.text)
        val average = span.mean.mean
        val words = when {
            average != null -> GooseFormatter.nights(span.averaged, GooseFormatter.duration(average), span.importedBeside)
            span.mean.needed <= 0 -> GooseMissing.NotLoaded.text
            else -> GooseMissing.TooFewNights(span.averaged, span.mean.needed).text
        }
        return listOfNotNull(words, GooseFormatter.restOrSickLeftOut(span.leftOut))
    }

    // The stages

    /** One stage as its row shows it. */
    class Stage(val kind: GooseNightStageKind, val shown: GooseShown, val track: GooseTrack, val note: String, val context: String = "")

    /** The scale is the same every night, in minutes, so places can be compared. The same numbers stand in `SleepNightRead.swift`. */
    fun track(kind: GooseNightStageKind, marker: Double? = null, earlier: List<Double> = emptyList(), band: GooseTrack.Band? = null): GooseTrack {
        val (low, high) = when (kind) {
            GooseNightStageKind.Deep -> 0.0 to 150.0
            GooseNightStageKind.Rem -> 0.0 to 200.0
            GooseNightStageKind.Light -> 100.0 to 360.0
            GooseNightStageKind.Awake -> 0.0 to 120.0
        }
        return GooseTrack(scaleLow = low, scaleHigh = high, marker = marker, earlier = earlier, band = band)
    }

    /** The stages of the night, whose minutes add up to the time in bed with what has none. */
    fun stages(day: SleepNightDay, before: RecoveryRead<SleepNightBefore>): List<Stage> {
        val night = day.night.night
        val figures = day.night.figures
        val minutes = LISTED.map { kind ->
            when (kind) {
                GooseNightStageKind.Deep -> figures?.deepMinutes
                GooseNightStageKind.Rem -> figures?.remMinutes
                GooseNightStageKind.Light -> figures?.lightMinutes
                GooseNightStageKind.Awake -> figures?.awakeMinutes
            }
        }
        val inBed = night?.let { (it.endTs - it.startTs) / 60.0 } ?: 0.0
        // With all of them the parts are rounded together, and the last one is the time without a stage.
        val whole = if (minutes.any { it == null }) null
        else GooseFormatter.minutesOfWhole((minutes.filterNotNull() + (night?.unstagedMinutes ?: 0.0)).map { (it * 60).roundToInt() })
        val missing = if (day.isOpen) GooseMissing.Settling else if (figures == null) missing(day) else GooseMissing.NotMeasured
        return LISTED.mapIndexed { index, kind ->
            val value = minutes[index]?.takeIf { !day.isOpen } ?: return@mapIndexed Stage(kind, GooseShown.Missing(missing), track(kind), "")
            val held = before.answer?.stages?.get(kind)
            val words = when (before) {
                RecoveryRead.Loading -> ""
                RecoveryRead.NotLoaded -> GooseMissing.NotLoaded.text
                is RecoveryRead.Done -> {
                    val difference = held?.week?.let { GooseFormatter.lengthDifference(value - it, "7 days") }
                    held?.band?.let { GooseFormatter.usual(GooseFormatter.lengthRange(it.low, it.high), difference) }
                        ?: difference?.text.orEmpty()
                }
            }
            Stage(
                kind, GooseShown.Value(whole?.get(index) ?: GooseFormatter.duration(value)), track(kind, value, held?.earlier.orEmpty(), held?.band),
                note = GooseFormatter.stage(value, inBed, "").trim(), context = words,
            )
        }
    }

    // The night before

    /** One figure of both nights. [line] is `This night 7h 40m, +28 min`, or why this night has no such figure. */
    class Compared(val name: String, val before: GooseShown, val line: String?)

    /** Why the night cannot be compared. Only the night of the calendar day before counts, never an older one. */
    fun whyNotCompared(day: SleepNightDay): String? = when {
        day.isOpen -> GooseMissing.Settling.text
        day.night.figures == null -> missing(day).text
        day.night.figuresBefore == null -> GooseFormatter.noNightBefore(day.nightsRecorded, "Compare")
        else -> null
    }

    fun compared(day: SleepNightDay): List<Compared> {
        val now = day.night.figures ?: return emptyList()
        val before = day.night.figuresBefore ?: return emptyList()
        if (whyNotCompared(day) != null) return emptyList()
        fun row(
            name: String, from: Double?, to: Double?, why: GooseMissing?, words: (Double) -> GooseReadout, change: (Double, Double) -> GooseReadout,
        ) = Compared(
            name, from?.let { GooseShown.Value(words(it)) } ?: GooseShown.Missing(GooseMissing.NotMeasured),
            line = when {
                from != null && to != null -> GooseFormatter.thisNight(words(to), change(from, to))
                to == null && why != null -> GooseFormatter.thisNightHasNone(why)
                else -> null
            },
        )
        fun length(name: String, from: Double?, to: Double?) = row(name, from, to, null, GooseFormatter::duration, GooseFormatter::lengthChange)
        fun rate(name: String, from: Double?, to: Double?, why: GooseMissing?) =
            row(name, from, to, why, GooseFormatter::heartRate) { a, b -> GooseFormatter.change(a, b, "bpm") }
        return listOf(
            length("Time asleep", before.asleepMinutes, now.asleepMinutes),
            length(GooseNightStageKind.Deep.text, before.deepMinutes, now.deepMinutes),
            length(GooseNightStageKind.Rem.text, before.remMinutes, now.remMinutes),
            length(GooseNightStageKind.Light.text, before.lightMinutes, now.lightMinutes),
            rate("Resting heart rate", before.restingHr?.toDouble(), now.restingHr?.toDouble(), why(day.row?.restingHrReading)),
            row("HRV", before.hrv, now.hrv, why(day.row?.hrvReading), GooseFormatter::hrv) { a, b -> GooseFormatter.change(a, b, "ms") },
            rate("Lowest heart rate", before.lowestHeartRate?.bpm, now.lowestHeartRate?.bpm, GooseMissing.NotEnoughHeartRate.takeIf { now.hasHours }),
        )
    }

    /** The core's own reason for a figure of this night that is missing. */
    private fun why(reading: CoreRead.NightReading?): GooseMissing? = when (reading?.missing) {
        "too_few_clean_beats", "beats_counted_twice" -> GooseMissing.TooFewCleanBeats
        "too_few_readings", "no_readings" -> GooseMissing.NotEnoughHeartRate
        else -> null
    }

    // Where it is from

    /** Whose night it is. A night that the user added or changed says so. */
    fun source(day: SleepNightDay): String? {
        val night = day.night.night
        val ref = night?.nightRef ?: day.row?.nightRef
        val figureSource = day.night.figures?.source
        val source = figureSource ?: ref?.originKind ?: return null
        return when {
            source == "manual" || ref?.originKind == "manual" -> "Added by you"
            night?.edited == true -> GooseFormatter.source(GooseValueSource.Edited)
            else -> GooseFormatter.source(
                watchSource(figureSource) ?: watchSource(ref?.ownerId) ?: when {
                    figureSource == "healthImport" ->
                        if (ref != null && !isWhoopOwner(ref.ownerId)) GooseValueSource.Strap else GooseValueSource.WhoopImport
                    figureSource != null -> GooseValueSource.Strap
                    ref?.originKind == "healthImport" && isWhoopOwner(ref.ownerId) -> GooseValueSource.WhoopImport
                    else -> GooseValueSource.Strap
                },
            )
        }
    }

    private fun watchSource(raw: String?): GooseValueSource? = when (raw?.lowercase()) {
        "apple-health", "apple_health" -> GooseValueSource.AppleHealth
        "health-connect", "health_connect" -> GooseValueSource.HealthConnect
        else -> null
    }

    private fun isWhoopOwner(ownerId: String?): Boolean {
        val id = ownerId?.lowercase() ?: return true
        return id == "my-whoop" || id.startsWith("whoop-")
    }
}
