package com.noop.ui.recovery

import android.content.Context
import androidx.compose.ui.unit.dp
import com.noop.alarm.PlannedBedtime
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.almostGone
import com.noop.biohack.format.at
import com.noop.biohack.format.noSleepTimes
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreBiohack
import com.noop.core.CoreBodyContext
import com.noop.core.CoreGooseWire
import com.noop.data.JournalStore
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseBeat
import com.noop.ui.designsystem.components.GooseColorRole
import com.noop.ui.designsystem.components.GooseDayLine
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseDayLineSeries
import com.noop.ui.designsystem.components.GooseLevelCurve
import com.noop.ui.designsystem.components.GooseLevelMeasure
import com.noop.ui.designsystem.components.GooseLevelPlot
import com.noop.ui.designsystem.components.GooseLevelPoint
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseNightGap
import com.noop.ui.designsystem.components.GooseNightHeart
import com.noop.ui.designsystem.components.GooseNightHeartForm
import com.noop.ui.designsystem.components.GooseNightStage
import com.noop.ui.designsystem.components.GoosePlaceholder
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.edgeToEdge
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** A section with nothing to draw keeps its title and says why. */
internal fun recoverySays(title: String, words: String, count: Int? = null): GooseSection =
    GooseSection(title = title, count = count, above = { GooseText(words, GooseType.Body) }) {}

private fun waits(title: String): GooseSection = GooseSection(title = title, above = { GoosePlaceholder(width = 104.dp) }) {}

/** The heart rate and the sleep stages of the night the score came from. */
internal fun recoveryNight(read: RecoveryRead<RecoveryDay>, isToday: Boolean, zone: ZoneId): GooseSection {
    val title = if (isToday) "Last night" else "The night before"
    val day = when (read) {
        RecoveryRead.Loading -> return waits(title)
        RecoveryRead.NotLoaded -> return recoverySays(title, GooseMissing.NotLoaded.text)
        is RecoveryRead.Done -> read.value
    }
    val isOpen = !day.isSettled
    val hours = day.hours(zone)
    val slept = day.night.night
    if (slept == null) {
        if (day.night.figures?.hasHours == false) return recoverySays(title, GooseFormatter.onlyNightTotals)
        // The hours of the plot of levels under it, so an empty night has the same clock.
        val reason = if (isOpen) GooseMissing.Settling else RecoveryWords.missingScore(day)
        return GooseSection(
            title = title, detail = if (isOpen) "Heart rate and sleep stages show when the night has settled." else null,
            above = {
                edgeToEdge {
                    GooseNightHeart(
                        beats = emptyList(), stages = emptyList(), form = GooseNightHeartForm.Strip, start = hours.first, end = hours.last,
                        zone = zone, gaps = listOf(GooseNightGap(hours.first, hours.last, reason)),
                    )
                }
            },
        ) {}
    }
    val stages = if (isOpen) emptyList() else slept.stages.mapNotNull { span ->
        RecoveryWords.stage(span.stage)?.let { GooseNightStage(it, span.start, span.end) }
    }
    val lowest = day.night.figures?.lowestHeartRate?.takeIf { !isOpen }?.let { GooseBeat(it.at, it.bpm) }
    return GooseSection(
        title = title, detail = "Heart rate, beats per minute", fact = GooseFormatter.timeRange(hours.first, hours.last, zone),
        above = {
            edgeToEdge {
                if (stages.isEmpty() && !isOpen) {
                    // A night that came without its stages is a line and nothing under it.
                    GooseDayLine(
                        lines = listOf(
                            GooseDayLineSeries(null, day.beats.map { GooseDayLineReading(it.at, it.bpm) }, GooseColorRole.TextPrimary),
                        ),
                        unit = GooseFormatter.heartRate(0.0).parts.first().unit.orEmpty(), start = hours.first, end = hours.last, zone = zone,
                        guide = { GooseFormatter.heartRate(it).parts.first().number },
                        read = { RecoveryWords.heartRate(day.beats, it) }, emptyReason = GooseMissing.NotEnoughHeartRate,
                    )
                } else {
                    GooseNightHeart(
                        beats = day.beats, stages = stages, form = GooseNightHeartForm.Strip, start = hours.first, end = hours.last, zone = zone,
                        lowest = lowest,
                    )
                }
            }
        },
    ) {}
}

/** What was on board at bedtime before the night, as the core lists it for that moment. */
internal data class RecoveryBoard(
    /** The core's bedtime of that evening. Each level names the moment it is for. */
    val moment: Long,
    /** It was set, or it is the usual one. An assumed one gets no beam for bed, because nobody goes to bed then. */
    val isPlanned: Boolean,
    val rows: List<Level>,
    val almostGone: List<String>,
    /** Logged that day, and nobody can give a level. */
    val withoutLevel: List<Compound>,
    /** The curves of the night. Which ones are drawn is the core's choice, made for bedtime. */
    val drawn: List<Curve> = emptyList(),
    val notDrawn: List<String> = emptyList(),
) {
    val totalCount: Int get() = rows.size + withoutLevel.size
    data class Compound(val id: String, val name: String)

    data class Level(val compound: Compound, val shown: GooseShown, val dosesLeftOut: String? = null)

    data class Curve(val compound: Compound, val measure: GooseLevelMeasure, val points: List<GooseLevelPoint>, val peak: Double)

    companion object {
        private const val WEEK = 7L * 86_400

        /** [hours] are those of the night woken from on [date]. The bedtime is the core's for the evening before. */
        suspend fun read(context: Context, date: LocalDate, hours: LongRange, zone: ZoneId): RecoveryBoard {
            val evening = date.minusDays(1)
            val (logged, own) = JournalStore.readBiohackStore(context, "the recovery page") { store ->
                store.metabolicLog(evening.toString())?.bedtimeEpochSec to store.listCustomCompounds()
            }.orNull() ?: error("The journal was not read")
            val bedtime = PlannedBedtime.of(context, evening, zone, logged)
            val bed = bedtime.epochSec
            val body = CoreBodyContext.forPk(context)
            suspend fun levels(from: Long) = CoreBiohack.snapshot24h(
                CoreBiohack.Snapshot24hArgs(
                    dbPath = CoreBiohack.defaultDbPath(context), zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(bed)),
                    nowEpochSec = bed, riverStartEpochSec = from, riverEndEpochSec = maxOf(hours.last, bed + 1), body = body,
                ),
            )
            val night = levels(from = minOf(bed, hours.first))
            // A share is of the compound's highest level in the week, as in Journal.
            val peaks = levels(from = bed - WEEK).rivers.associate { it.compoundId to it.peakCanonical }
            val specs = own.associateBy { it.id }
            fun spec(id: String): PkCompoundSpec? = ClinicalCatalog.findByIdOrAlias(id) ?: specs[id]
            fun compound(id: String) = Compound(id, spec(id)?.name ?: id)

            val scales = night.onBoard.associate { it.compoundId to Scale.of(it.displayUnitLabel, spec(it.compoundId)) }
            val curves = night.rivers.mapNotNull { river ->
                val scale = scales[river.compoundId] ?: return@mapNotNull null
                val measure = scale.measure ?: return@mapNotNull null
                val peak = maxOf(peaks[river.compoundId] ?: 0.0, river.peakCanonical).takeIf { it > 0 } ?: return@mapNotNull null
                val samples = river.centralSamples.values
                val span = night.riverEndEpochSec - night.riverStartEpochSec
                // The core's samples stand evenly from the start of its window to the end.
                val points = samples.mapIndexed { index, level ->
                    GooseLevelPoint(night.riverStartEpochSec + index * span / maxOf(1, samples.size - 1), level * scale.factor)
                }.filter { it.at in hours }
                river.compoundId to (
                    Curve(compound(river.compoundId), measure, points, peak * scale.factor) to
                        CoreBiohack.LevelCurve(river.compoundId, river.slot, FloatArray(samples.size) { (samples[it] / peak).toFloat() })
                    )
            }.toMap()
            val choice = if (curves.isEmpty()) CoreBiohack.LevelChoice(emptyList(), emptyList()) else CoreBiohack.levelChoice(
                curves.values.map { it.second }, night.riverStartEpochSec, night.riverEndEpochSec, moment = bed, figure = null,
            )
            // The curves' order first, and then the core's own.
            val order = (choice.drawn + choice.notDrawn).withIndex().associate { (place, id) -> id to place }
            return RecoveryBoard(
                moment = bed, isPlanned = bedtime.known != null,
                rows = night.onBoard.sortedBy { order[it.compoundId] ?: Int.MAX_VALUE }.map {
                    val scale = scales[it.compoundId]
                    Level(
                        compound(it.compoundId), scale?.shown(it.activeNowCanonical) ?: GooseShown.Missing(GooseMissing.NotLoaded),
                        it.dosesLeftOut?.text,
                    )
                },
                almostGone = night.almostGoneIds.map { compound(it).name },
                withoutLevel = night.withoutLevelIds.map(::compound),
                drawn = choice.drawn.mapNotNull { curves[it]?.first },
                notDrawn = choice.notDrawn.map { compound(it).name },
            )
        }
    }

    /**
     * How a level the core solved is written: in the unit the compound is dosed in. [measure] is null for a share of a strongest phase,
     * which is no amount, so such a compound has its row and no curve.
     */
    private class Scale(val measure: GooseLevelMeasure?, val factor: Double) {
        fun shown(canonical: Double): GooseShown {
            val level = canonical * factor
            return GooseShown.Value(measure?.readout(level) ?: GooseFormatter.percent(level)).withReason()
        }

        companion object {
            /** Null for a unit nobody knows: a level in it is no number. */
            fun of(solved: String, spec: PkCompoundSpec?): Scale? {
                if (solved == "g/dL") return Scale(GooseLevelMeasure.BloodAlcohol, 1.0)
                if (solved.startsWith("%")) return Scale(null, 1.0)
                val unit = DoseUnit.fromCode(solved) ?: return null
                val dosed = spec?.defaultDose?.unit?.takeIf { it.family == unit.family } ?: unit
                return Scale(GooseLevelMeasure.Dose(dosed), unit.toCanonicalFactor / dosed.toCanonicalFactor)
            }
        }
    }
}

private const val BOARD_TITLE = "On board overnight"

/** [day] gives the hours of the plot. [open] takes a compound's id. */
internal fun recoveryOnBoard(
    day: RecoveryDay?, read: RecoveryRead<RecoveryBoard>, isToday: Boolean, now: Long, zone: ZoneId, hasFailed: Boolean, open: (String) -> Unit,
): GooseSection {
    if (hasFailed || read is RecoveryRead.NotLoaded) return recoverySays(BOARD_TITLE, GooseMissing.NotLoaded.text)
    val board = read.answer
    if (day == null || board == null) return waits(BOARD_TITLE)
    val gone = GooseFormatter.almostGone(board.almostGone)
    if (board.rows.isEmpty() && board.withoutLevel.isEmpty()) return recoverySays(BOARD_TITLE, gone ?: "Nothing was on board that night.", count = 0)
    val hours = day.hours(zone)
    return GooseSection(
        title = BOARD_TITLE, count = board.totalCount,
        detail = if (day.night.night != null) null else GooseFormatter.noSleepTimes(hours.first, hours.last, zone),
        note = if (gone == null) null else ({ GooseText(gone, GooseType.Detail) }),
        above = if (board.drawn.isEmpty()) null else ({
            edgeToEdge {
                GooseLevelPlot(
                    curves = board.drawn.map { GooseLevelCurve(markOf(it.compound.id), it.compound.name, it.measure, it.points, it.peak) },
                    start = hours.first, end = hours.last, zone = zone, height = 138.dp, others = board.notDrawn,
                    now = if (isToday) now else null, bed = board.moment.takeIf { board.isPlanned && it in hours },
                )
            }
        }),
    ) {
        for (level in board.rows) {
            GooseListRow(
                title = level.compound.name, kind = GooseRowKind.Value(level.shown), detail = GooseFormatter.at(board.moment, zone),
                note = level.dosesLeftOut, mark = markOf(level.compound.id), open = { open(level.compound.id) },
            )
        }
        for (compound in board.withoutLevel) {
            val mark = markOf(compound.id)
            GooseListRow(
                title = compound.name, mark = mark, open = { open(compound.id) },
                // No model, or no dose with an amount that can be measured.
                kind = GooseRowKind.Value(GooseShown.Missing(if (mark == GooseMark.NoCurve) GooseMissing.NoCurve else GooseMissing.NotMeasured)),
            )
        }
    }
}

/** What stands here was logged, so a compound without a place has no curve. */
private fun markOf(id: String): GooseMark {
    val places = GooseCompoundColors.places
    return (places[GooseCompoundColors.canonicalKey(id)] ?: places[id])?.let(GooseMark::Place) ?: GooseMark.NoCurve
}
