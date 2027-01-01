package com.noop.ui.strain

import android.content.Context
import com.noop.analytics.EffortScore
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.biohack.format.GooseValueSource
import com.noop.biohack.format.daysScored
import com.noop.biohack.format.restingHeartRate
import com.noop.biohack.format.strainOf21
import com.noop.biohack.format.zone
import com.noop.biohack.format.zoneBeats
import com.noop.biohack.format.zoneTimes
import com.noop.core.CoreHeartZones
import com.noop.core.CoreHistoryRebuild
import com.noop.core.CoreRead
import com.noop.core.CoreWorkoutEffort
import com.noop.core.ReadResult
import com.noop.data.JournalStore
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.WorkoutRow
import com.noop.domain.GooseLogic
import com.noop.domain.WorkoutEditing
import com.noop.domain.WorkoutSource
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseNight
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.recovery.RecoveryDay
import com.noop.ui.trends.GooseBaselines
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor

// What the pages about strain and sessions read, and which of the formatter's words belongs to it. The twin of `StrainDay.swift`.
// Every figure is the core's. What stands here beside it is a sum of the sessions that are listed on the same page.

internal class NotRead(op: String) : Exception(op)

internal fun <Answer> ReadResult<Answer>.optionalOrNotRead(op: String): Answer? = when (this) {
    is ReadResult.Ready -> value
    ReadResult.Missing -> null
    is ReadResult.Failed -> throw NotRead(op)
}

internal fun <Answer> ReadResult<Answer>.requireOrNotRead(op: String): Answer = when (this) {
    is ReadResult.Ready -> value
    ReadResult.Missing, is ReadResult.Failed -> throw NotRead(op)
}

internal fun strainDayOf(moment: Long, zone: ZoneId): LocalDate =
    com.noop.domain.LogicalDay.of(Instant.ofEpochSecond(moment), zone)

/** A measured distribution must account for the credited seconds under these same reserve limits. */
internal fun EffortScore.EffortResult.measuredSeconds(zones: CoreHeartZones.Zones?): List<Long>? {
    if (zones == null || zones.maxHr != hrMax || zones.restingHr != restingHR ||
        zoneScheme != EffortScore.ZoneScheme.HRR50.raw) return null
    return zoneSeconds?.takeIf { it.size == 6 && it.all { seconds -> seconds >= 0 } && creditedSeconds > 0 && it.sum() == creditedSeconds }
}

/** The sessions the pages list: cross-source duplicates of one activity collapsed into the richer row (A8). */
internal fun strainDayWorkouts(rows: List<WorkoutRow>): List<WorkoutRow> = WorkoutEditing.dedupCrossSource(rows)

/** One session as every page shows it: the stored row and the core's figure for its energy. */
internal data class GooseSession(val row: WorkoutRow, val energy: CoreRead.WorkoutEnergy?) {
    val name: String get() = WorkoutEditing.displaySport(row.sport)

    /** Without its pauses. */
    val seconds: Double
        get() {
            val elapsed = (row.endTs - row.startTs).coerceAtLeast(0L).toDouble()
            return row.durationS?.takeIf { it.isFinite() && it >= 0 }?.coerceAtMost(elapsed) ?: elapsed
        }
    val minutes: Double get() = seconds / 60

    /** Its strain, 0 to 21. One without has not enough heart rate for it. */
    val strain: GooseShown
        get() = GooseLogic.effortToWhoopStrain(row.strain?.takeIf(Double::isFinite))?.let { GooseShown.Value(GooseFormatter.strain(it)) }
            ?: GooseShown.Missing(GooseMissing.NotEnoughHeartRate)

    val isFromWhoop: Boolean get() = WorkoutEditing.classify(row.source) == WorkoutSource.WHOOP
    val hasImportedEnergy: Boolean get() = isFromWhoop && energy != null && !energy.withoutHeartRate && row.energyKcal == energy.kcal

    companion object {
        /** The stored sessions since [first], the newest first, each once whatever number of apps know it, and each with its energy. */
        suspend fun read(first: Long, stored: suspend () -> List<WorkoutRow>): List<GooseSession> =
            strainDayWorkouts(stored()).filter { it.startTs >= first }.sortedByDescending { it.startTs }
                .map { row -> GooseSession(row, CoreRead.workoutEnergyResult(row).optionalOrNotRead("read.workoutEnergy")) }
    }
}

/** A sum over sessions, and how many of them it rests on. */
internal data class GooseSessionSum(
    val value: Double,
    val count: Int,
    /** All of them came from a WHOOP import with this figure. */
    val isImported: Boolean = false,
    /** Without heart rate in one of them, it is an estimate. */
    val isEstimated: Boolean = false,
) {
    companion object {
        fun energy(sessions: List<GooseSession>): GooseSessionSum? {
            val known = sessions.mapNotNull { session -> session.energy?.let { session to it } }
            if (known.isEmpty()) return null
            return GooseSessionSum(
                known.sumOf { it.second.kcal }, known.size,
                isImported = known.all { it.first.hasImportedEnergy },
                isEstimated = known.any { it.second.withoutHeartRate },
            )
        }

        /** Whole minutes of each, so that the sum is that of the rows on the page. */
        fun minutes(sessions: List<GooseSession>): GooseSessionSum? =
            if (sessions.isEmpty()) null else GooseSessionSum(sessions.sumOf { floor(it.minutes + 0.5) }, sessions.size)
    }
}

/** What the Strain page of one day asks of the core. */
internal data class StrainDay(
    val date: LocalDate,
    /** Today on the phone's clock: a day that has not ended yet is open and left out of averages. */
    val today: LocalDate = date.plusDays(1),
    /** Nothing when nothing is stored for the day. */
    val row: CoreRead.Day? = null,
    /** The stored scores, the last [HISTORY_DAYS] days. */
    val scores: Map<LocalDate, CoreRead.Point> = emptyMap(),
    /** The rest and sick days, which no average takes in. */
    val leftOut: Set<String> = emptySet(),
    val rebuild: CoreHistoryRebuild.Rebuild? = null,
    /** The average of the seven days before, 0 to 21. */
    val weekBefore: GooseBaselines.CoreMean = GooseBaselines.CoreMean(null),
    val summaries: Map<Int, List<String>> = emptyMap(),
    val nightsRecorded: Int? = null,
    /** The day's own, and those of the days before it, both the newest first. */
    val sessions: List<GooseSession> = emptyList(),
    val earlier: List<GooseSession> = emptyList(),
    val inLast30Days: Int = 0,
    /** The day's score with its line through the day. The core counts it from midnight to midnight. */
    val effort: CoreWorkoutEffort.DayEffort? = null,
    val zones: CoreHeartZones.Zones? = null,
    /** Seconds under zone 1 and in zones 1 to 5 in the day's sessions, as the core counts each. Empty when none has enough heart rate. */
    val zoneSeconds: List<Long> = emptyList(),
    /** One session or more is not in [zoneSeconds]. */
    val isZonesPartial: Boolean = false,
    val steps: Double? = null,
    /** When the day's doses were taken, in order. Null when the journal could not be read. */
    val doses: List<Long>? = emptyList(),
) {
    val strain: Double? get() = GooseLogic.effortToWhoopStrain(row?.effort?.takeIf(Double::isFinite))

    /** The line of strain through the day, 0 to 21. */
    val line: List<GooseDayLineReading>
        get() = effort?.curve.orEmpty().mapNotNull { (at, value) -> GooseLogic.effortToWhoopStrain(value)?.let { GooseDayLineReading(at, it) } }

    val energy: GooseSessionSum? get() = GooseSessionSum.energy(sessions)
    val active: GooseSessionSum? get() = GooseSessionSum.minutes(sessions)

    /** The session with the highest heart rate of the day. */
    val peak: GooseSession? get() = sessions.filter { it.row.maxHr != null }.maxByOrNull { it.row.maxHr ?: 0 }
    val metres: GooseSessionSum?
        get() = sessions.mapNotNull { it.row.distanceM?.takeIf { metres -> metres.isFinite() && metres > 0 } }
            .takeIf { it.isNotEmpty() }?.let { GooseSessionSum(it.sum(), it.size) }

    /** The strain the plot shows for a day before the page's. */
    fun strainOf(day: LocalDate): Double? =
        if (day == date) strain else GooseLogic.effortToWhoopStrain(scores[day]?.value?.takeIf(Double::isFinite))

    private fun isOpen(day: LocalDate): Boolean = !day.isBefore(today) || scores[day]?.isOpen == true
    private fun sourceOf(day: LocalDate): String? = if (day == date) row?.effortSource else scores[day]?.source

    /** The days an average may take: those that are over and are no rest or sick days. */
    fun finished(from: LocalDate, to: LocalDate): List<Pair<LocalDate, Double>> =
        generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.filter { !isOpen(it) && it.toString() !in leftOut }
            .mapNotNull { day -> strainOf(day)?.let { day to it } }.toList()

    /**
     * `7 days scored, average 12.4`, and what the average leaves out: a day that is not over, and rest and sick days. When the days are of
     * two kinds it is of those Goose scored, and the others are counted. The average is the core's.
     */
    private fun summary(count: Int): List<String> {
        val from = date.minusDays(count - 1L)
        val compared = finished(from, date)
        val (imported, own) = compared.partition { (day, _) -> sourceOf(day) == "imported" }
        val isMixed = own.isNotEmpty() && imported.isNotEmpty()
        val averaged = if (own.isEmpty()) imported else own
        val answer = GooseBaselines.mean(CoreRead.Metric.Effort.key, averaged, from, date)
        // The rule of how many days a range needs is the core's, asked also when there is none to average.
        val needed = answer.needed.takeIf { it > 0 } ?: GooseBaselines.mean(CoreRead.Metric.Effort.key, listOf(date to 0.0), from, date).needed
        val average = answer.mean
        val days = generateSequence(from) { it.plusDays(1) }.take(count).filter { !isOpen(it) && strainOf(it) != null && it.toString() in leftOut }.count()
        val words = when {
            answer.notLoaded || (average == null && needed <= 0) -> listOf(GooseMissing.NotLoaded.text)
            average != null ->
                listOf(GooseFormatter.daysScored(averaged.size, GooseFormatter.strain(average), if (isMixed) imported.size else 0))
            else -> listOfNotNull(
                GooseMissing.TooFewDays(averaged.size, needed).text,
                GooseFormatter.daysScored(0, GooseFormatter.strain(0.0), imported.size).takeIf { isMixed },
            )
        }
        return words + listOfNotNull(GooseFormatter.restOrSickLeftOut(days))
    }

    companion object {
        val RANGES = listOf(7, 14, 30, 90)
        private const val HISTORY_DAYS = 98L

        /** How many days "All sessions" counts here. */
        const val LISTED_DAYS = 30L

        suspend fun read(context: Context, date: LocalDate, today: LocalDate, zone: ZoneId, stored: suspend () -> List<WorkoutRow>): StrainDay {
            CoreRead.open(context)
            if (!TrendsAndPhysiologyStore.isCoreAvailable) throw NotRead("open")
            val iso = date.toString()
            val first = date.minusDays(HISTORY_DAYS - 1)
            val row = CoreRead.dayResult(iso).optionalOrNotRead("read.day")
            val scores = CoreRead.seriesResult(CoreRead.Metric.Effort, first.toString(), iso)
                .requireOrNotRead("read.series").associateBy { LocalDate.parse(it.day) }
            val leftOut = CoreRead.daysLeftOutResult(first.toString(), iso).requireOrNotRead("read.daysLeftOut")

            val listed = GooseSession.read(BiologicalDayWindow.of(date.minusDays(LISTED_DAYS), zone).startEpochSec, stored)
            val byDay = listed.map { it to strainDayOf(it.row.startTs, zone) }
            val sessions = byDay.filter { it.second == date }.map { it.first }

            val zones = CoreHeartZones.forDayResult(iso).optionalOrNotRead("read.heartRateZones")
            var zoneSeconds = emptyList<Long>()
            var isPartial = false
            for (session in sessions) {
                val stretch = session.row
                val seconds = CoreWorkoutEffort.readWorkoutResult(
                    context, stretch.startTs, stretch.endTs, stretch.source, stretch.deviceId, stretch.sport,
                ).optionalOrNotRead("read.workoutEffort")?.effort?.measuredSeconds(zones)
                if (seconds == null) {
                    isPartial = true
                } else {
                    zoneSeconds = if (zoneSeconds.isEmpty()) seconds else zoneSeconds.zip(seconds) { a, b -> a + b }
                }
            }
            val window = BiologicalDayWindow.of(date, zone)
            val day = StrainDay(
                date = date, today = today, row = row, scores = scores, leftOut = leftOut,
                rebuild = CoreHistoryRebuild.readResult().optionalOrNotRead("read.historyRebuild"),
                nightsRecorded = CoreRead.nightsRecordedResult(iso).optionalOrNotRead("read.nightsRecorded"),
                sessions = sessions, earlier = byDay.filter { it.second.isBefore(date) }.take(3).map { it.first },
                inLast30Days = byDay.count { it.second.isAfter(today.minusDays(LISTED_DAYS)) },
                effort = CoreWorkoutEffort.readDayResult(context, iso, curve = true).optionalOrNotRead("read.dayEffort"),
                zones = zones,
                zoneSeconds = zoneSeconds, isZonesPartial = isPartial,
                steps = CoreRead.seriesResult(CoreRead.Metric.Steps, iso, iso).requireOrNotRead("read.series").firstOrNull()?.value,
                doses = JournalStore.readBiohackStore(context, "the strain page") { store ->
                    store.dosesForWindow(window.startEpochSec, window.endEpochSec - 1).map { it.takenAtEpochSec }.sorted()
                }.orNull(),
            )
            return day.copy(
                weekBefore = RecoveryDay.weekMean(CoreRead.Metric.Effort.key, day.finished(date.minusDays(7), date.minusDays(1)), date),
                summaries = RANGES.associateWith { day.summary(it) },
            )
        }
    }
}

/** Which of the formatter's words belongs to what the core answered about a day's strain. No number is made here. */
internal object StrainWords {
    /** The strain of the day, or why there is none, as the row on Today says it. */
    fun strain(day: StrainDay, isPaired: Boolean): GooseShown =
        day.strain?.let { GooseShown.Value(GooseFormatter.strainOf21(it)) } ?: GooseShown.Missing(whyNone(day, isPaired))

    private fun whyNone(day: StrainDay, isPaired: Boolean): GooseMissing = when {
        day.row?.scoresBeingWorkedOut == true || day.rebuild?.waits(day.date) == true -> GooseMissing.BeingWorkedOut
        !isPaired && day.nightsRecorded == 0 -> GooseMissing.NoStrap
        else -> when (day.row?.effortRefusal) {
            EffortScore.Refusal.NO_MAXIMUM_HEART_RATE, EffortScore.Refusal.NO_RESTING_HEART_RATE, EffortScore.Refusal.INVALID_RESERVE ->
                GooseMissing.NotMeasured
            else -> GooseMissing.NotEnoughHeartRate
        }
    }

    /** Against the average of the seven days before it, which leaves out rest and sick days. The core has no average of too few. */
    fun against7Days(strain: Double, day: StrainDay): GooseShown {
        val week = day.weekBefore
        val mean = week.mean
        return when {
            mean != null -> GooseShown.Value(
                GooseReadout(listOf(GooseReadoutPart(GooseFormatter.difference(strain - mean, decimals = 1, against = "").parts.first().number))),
            )
            week.notLoaded || week.needed <= 0 -> GooseShown.Missing(GooseMissing.NotLoaded)
            else -> GooseShown.Missing(GooseMissing.TooFewDays(day.finished(day.date.minusDays(7), day.date.minusDays(1)).size, week.needed))
        }
    }

    /** The days of the plot, each on the scale of 0 to 21. The column of the page's day is the figure over it. */
    fun days(day: StrainDay, count: Int, isPaired: Boolean): List<GooseNight> = (count - 1 downTo 0).map { back ->
        val one = day.date.minusDays(back.toLong())
        val strain = day.strainOf(one)
        val missing = when {
            back == 0 -> whyNone(day, isPaired)
            day.scores[one]?.isBeingWorkedOut == true -> GooseMissing.BeingWorkedOut
            else -> GooseMissing.NotEnoughHeartRate
        }
        GooseNight(one, strain?.let { GooseShown.Value(GooseFormatter.strain(it)) } ?: GooseShown.Missing(missing), height = (strain ?: 0.0) / 21)
    }

    /** Which rate is missing when that is why there is no strain, or that the resting one is of other nights. Nothing on an ordinary day. */
    fun restsOn(day: StrainDay): String? {
        if (day.strain == null) return when (day.row?.effortRefusal) {
            EffortScore.Refusal.NO_MAXIMUM_HEART_RATE -> "Strain needs your highest heart rate. Enter it or your date of birth in Profile."
            EffortScore.Refusal.NO_RESTING_HEART_RATE -> "Strain needs a resting heart rate. A night with the strap gives one."
            EffortScore.Refusal.INVALID_RESERVE -> "Your resting and your highest heart rate are too close to each other for a strain."
            else -> null
        }
        return day.row?.effortRestingHeartRate?.let { GooseFormatter.restingHeartRate(it.bpm, it.nights) }
    }

    /** Whose score it is. A day without one has nothing to name. */
    fun source(day: StrainDay): String? {
        if (day.strain == null) return null
        return when (day.row?.effortSource) {
            "strap" -> GooseFormatter.source(GooseValueSource.Strap)
            "imported" -> GooseFormatter.source(GooseValueSource.WhoopImport)
            else -> GooseSourceLabel.scoreSource(day.row?.effortSource, day.row?.effortAlsoFrom, day.row?.effortDevice, beingWorkedOut = false)
        }
    }

    /** Goose worked the day's strain out itself, so its line through the day ends at the figure. An imported one is one number. */
    fun hasLine(day: StrainDay): Boolean = day.strain != null && day.row?.effortSource != "imported"
}

/**
 * The six zones as rows, zone 5 first: the name and the beats, the time of the whole, and a bar under them. Strain, a session and a live
 * session all draw these.
 */
internal data class GooseZoneRow(val number: Int, val beats: String, val time: GooseReadout, val seconds: Long, val whole: Long) {
    companion object {
        /** [seconds] are those under zone 1 and in zones 1 to 5. */
        fun all(seconds: List<Long>, zones: CoreHeartZones.Zones?): List<GooseZoneRow> {
            if (seconds.size != 6) return emptyList()
            val times = GooseFormatter.zoneTimes(seconds.map { it.toInt() })
            return (5 downTo 0).map { number ->
                val limits = zones?.zones?.firstOrNull { it.number == maxOf(1, number) }
                val beats = when {
                    limits == null -> GooseMissing.NotLoaded.text
                    number == 0 -> GooseFormatter.zoneBeats(first = null, last = limits.firstBpm)
                    else -> GooseFormatter.zoneBeats(first = limits.firstBpm, last = limits.lastBpm.takeIf { number < 5 })
                }
                GooseZoneRow(number, beats, times[number], seconds[number], seconds.sum())
            }
        }

        /**
         * A session that runs, after [minutes] of it. The core counts zones 1 to 5 and not yet what lies under them, so zone 0 has no
         * row, and what is in none of the five stays in the whole.
         */
        fun running(seconds: List<Double>, minutes: Double, zones: CoreHeartZones.Zones): List<GooseZoneRow> {
            val counted = seconds.map { floor(it + 0.5).toLong() }
            return all(listOf(maxOf(0L, minutes.toLong() * 60 - counted.sum())) + counted, zones).filter { it.number > 0 }
        }

        /** Another app drew these zones. Show only the ones it reported, without reserve labels. */
        fun imported(given: GooseWorkoutHrMath.ImportedZones, length: Double): List<GooseZoneRow> {
            val minutes = given.minutes
            val seconds = (listOf(maxOf(0.0, length - minutes.sum())) + minutes).map { floor(it * 60 + 0.5).toLong() }
            val times = GooseFormatter.zoneTimes(seconds.map { it.toInt() })
            return (5 downTo 0).filterNot { it in given.unknown }.map { number ->
                GooseZoneRow(
                    number, if (number == 0) "Below zone 1, or not counted" else "As the other app counted it", times[number], seconds[number], seconds.sum(),
                )
            }
        }
    }
}

/**
 * What a finger reads on the heart rate of a session: the reading nearest to [moment], and the core's zone of it. Nothing in a silence
 * longer than [silence].
 */
internal fun nearest(moment: Long, beats: List<GooseDayLineReading>, zones: CoreHeartZones.Zones?, silence: Long): List<Pair<String, GooseShown>> {
    val beat = beats.minByOrNull { abs(it.at - moment) }?.takeIf { abs(it.at - moment) <= silence / 2 } ?: return emptyList()
    val bpm = beat.value ?: return emptyList()
    return listOf(zones?.let { GooseFormatter.zone(it.zoneNumber(bpm) ?: 0) }.orEmpty() to GooseShown.Value(GooseFormatter.heartRate(bpm)))
}
