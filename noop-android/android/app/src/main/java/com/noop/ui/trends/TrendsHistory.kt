package com.noop.ui.trends

import com.noop.core.CoreDoseRules
import com.noop.core.CoreGooseWire
import com.noop.data.AlignedNightsDto
import com.noop.data.BiomarkerIntervalDto
import com.noop.data.CalibrationDto
import com.noop.data.CalibrationStage
import com.noop.data.GoldenSnapshot
import com.noop.data.ProgramRollupDto
import java.time.LocalDate
import java.time.ZoneId

/** One scored day as Aligned Nights reads it: `null` where the day was not measured, never `0`. */
internal data class TrendsDay(
    val day: LocalDate,
    val hrvMs: Double?,
    val restingHrBpm: Double?,
    val sleepMinutes: Double?,
    val recoveryPct: Double?,
)

/** A compound's nights, each by the day it ended on: those after a dose, and those far enough from one to compare with. */
internal data class TrendsNightDays(
    val exposed: Set<LocalDate>,
    val unexposed: Set<LocalDate>,
    /** How many of the window's nights are rest or sick days, and on neither side. */
    val leftOut: Int = 0,
    /** The rest and sick days could not be read, so there is no night on any side. */
    val notLoaded: Boolean = false,
)

/** One compound's nights as the core paired them with its doses. */
internal data class TrendsDoseNights(val aligned: AlignedNightsDto, val days: TrendsNightDays)

/**
 * The nights Trends sets against a compound's doses. Which night a dose belongs to is the core's (`goose.doseNights`): the
 * first sleep that ends after it, so an evening dose is never read against the sleep before it.
 */
internal object TrendsNights {
    const val REQUIRED_EVENTS = 3
    private const val RADIUS = 2
    val offsets: List<Int> = (-RADIUS..RADIUS).toList()

    /** Every logged compound's nights over the window of [days], up to the night after [today]'s doses. */
    suspend fun load(doses: List<Pair<String, Long>>, days: List<TrendsDay>, today: LocalDate, zone: ZoneId, first: LocalDate? = null): Map<String, TrendsDoseNights> {
        val start = first ?: days.minOfOrNull { it.day } ?: today.minusDays(90)
        val count = (today.plusDays(2).toEpochDay() - start.toEpochDay()).toInt().coerceAtLeast(1)
        val rows = days.map { CoreGooseWire.TrendsInputs.Day(it.day.toString(), it.hrvMs, it.restingHrBpm, it.sleepMinutes, it.recoveryPct) }
        val eligible = if (first == null) doses else doses.filter { com.noop.domain.nightAfterDose(it.second, zone) in start..today }
        return eligible.groupBy({ TrendsCompounds.key(it.first) }, { it.second }).mapValues { (id, taken) ->
            val nights = CoreDoseRules.nights(id, taken, rows, start, count, zone)
            fun dates(idx: List<Int>) = idx.map { start.plusDays(it.toLong()) }.toSet()
            val split = TrendsNightDays(
                dates(nights.split.exposed), dates(nights.split.unexposed),
                leftOut = nights.split.leftOut?.size ?: 0, notLoaded = nights.daysNotLoaded == true,
            )
            TrendsDoseNights(nights.aligned, split)
        }
    }

    fun mean(values: List<Double?>): Double? {
        val finite = values.filterNotNull().filter { it.isFinite() }
        return if (finite.isEmpty()) null else finite.sum() / finite.size
    }

    /** The live calibration count: nights with HRV, resting HR and sleep all measured (the Core seeding rule). */
    fun calibration(days: List<TrendsDay>, requiredNights: Int = 4): CalibrationDto {
        val valid = days.count { (it.hrvMs ?: 0.0) > 0 && (it.restingHrBpm ?: 0.0) > 0 && (it.sleepMinutes ?: 0.0) > 0 }
        val calibrated = valid >= requiredNights
        return CalibrationDto(
            currentNights = valid, requiredNights = requiredNights, trustedNights = 14, isCalibrated = calibrated,
            stage = if (calibrated) CalibrationStage.CALIBRATED else if (valid == 0) CalibrationStage.DAY0_EMPTY else CalibrationStage.SEEDING,
            progressDescriptor = if (calibrated) "Baseline calibrated · $valid nights" else "Night $valid of $requiredNights",
        )
    }
}

/**
 * Everything Door 3 renders besides the daily series, read once from one source: the golden snapshot a fixture
 * carries, or the live rows. Every alignment, rollup and lab delta is the Core's; this type only gathers them, so the
 * instruments never re-derive a baseline or a delta.
 */
internal class TrendsHistory(
    compounds: List<String>,
    val alignedNights: List<AlignedNightsDto>,
    doseEpochs: Map<String, List<Long>>,
    val zone: ZoneId,
    val calibration: CalibrationDto,
    val programRollups: List<ProgramRollupDto>,
    biomarkerDeltas: List<BiomarkerIntervalDto>,
    /** Each compound's nights by its canonical id. A compound the core has not answered for is absent. */
    private val nights: Map<String, TrendsNightDays> = emptyMap(),
    /** Mornings with a reading after the live reader removes open nights. The split describes exposure only. */
    private val finishedDays: Set<LocalDate> = emptySet(),
) {
    /** Every compound in the wearer's history, first-seen order. No whitelist and no cap. */
    val compounds: List<String> = TrendsCompounds.unique(compounds)
    val doseEpochs: Map<String, List<Long>> = doseEpochs.entries
        .groupBy({ TrendsCompounds.key(it.key) }, { it.value })
        .mapValues { (_, lists) -> lists.flatten().distinct().sorted() }

    /** Longitudinal lab deltas, trends' and every rollup's, de-duplicated by marker and draw dates. */
    val biomarkerDeltas: List<BiomarkerIntervalDto> = dedupe(biomarkerDeltas + programRollups.flatMap { it.biomarkerDeltas })

    fun nightDays(compoundId: String): TrendsNightDays? = nights[TrendsCompounds.key(compoundId)]

    /** The alignment for any compound id at all. An id with no alignment abstains with the dose nights this screen knows. */
    fun aligned(compoundId: String): AlignedNightsDto {
        val key = TrendsCompounds.key(compoundId)
        alignedNights.firstOrNull { TrendsCompounds.key(it.compoundId) == key }?.let { return it }
        return AlignedNightsDto(
            compoundId = key, eventCount = nights[key]?.exposed.orEmpty().size, requiredEvents = TrendsNights.REQUIRED_EVENTS,
            isAbstained = true, nights = emptyList(), hrvDeltaMs = null, rhrDeltaBpm = null, sleepDeltaMinutes = null,
        )
    }

    /** Match the actual log to a finished wake admitted by the Core split, including pre-rollover logs. */
    fun latestNightZero(compoundId: String): Pair<Long, LocalDate>? {
        val admitted = nightDays(compoundId)?.takeUnless { it.notLoaded }?.exposed ?: return null
        val logs = doseEpochs[TrendsCompounds.key(compoundId)].orEmpty()
        for (epoch in logs.asReversed()) {
            val wake = com.noop.domain.nightAfterDose(epoch, zone)
            if (wake in admitted && wake in finishedDays) return epoch to wake
        }
        return null
    }

    /** The programs whose window overlaps `[from, to]` (ISO days): the exposure a lab interval actually spans. */
    fun programs(from: String?, to: String): List<ProgramRollupDto> = programRollups.filter { rollup ->
        rollup.startDayIso <= to && (from == null || (rollup.endDayIso ?: to) >= from)
    }

    companion object {
        fun dedupe(deltas: List<BiomarkerIntervalDto>): List<BiomarkerIntervalDto> =
            deltas.distinctBy { "${it.markerKey}|${it.previousDate.orEmpty()}|${it.latestDate}" }
                .sortedWith(compareByDescending<BiomarkerIntervalDto> { it.latestDate }.thenBy { it.displayName })

        /** Every compound a fixture carries, in first-seen order. */
        fun compoundIds(s: GoldenSnapshot): List<String> = TrendsCompounds.unique(
            s.alignedNights.map { it.compoundId } + s.trends.overlays.map { it.compoundId } +
                s.pkOverlay.lanes.map { it.compoundId } + s.substances.rivers.map { it.compoundId } +
                s.today.doseMarks.map { it.compoundId },
        )

        /** A fixture launch: the file's own alignments, rollups and lab deltas, never recomputed. The file has no [nights]. */
        fun fromGolden(s: GoldenSnapshot, nights: Map<String, TrendsNightDays> = emptyMap()): TrendsHistory {
            val epochs = s.today.doseMarks.groupBy({ it.compoundId }, { it.takenAtEpochSec })
            return TrendsHistory(
                compounds = compoundIds(s), alignedNights = s.alignedNights, doseEpochs = epochs,
                zone = ZoneId.of(s.timeZoneId), calibration = s.calibration, programRollups = s.programRollups,
                biomarkerDeltas = s.trends.biomarkerDeltas, nights = nights,
            )
        }

        /**
         * A live read: every logged compound, most recently dosed first, with the [nights] the core paired with its doses
         * ([TrendsNights.load]). No program rollups or lab deltas are invented here.
         */
        fun live(
            doses: List<Pair<String, Long>>,
            days: List<TrendsDay>,
            zone: ZoneId,
            nights: Map<String, TrendsDoseNights>,
            biomarkerDeltas: List<BiomarkerIntervalDto> = emptyList(),
            programRollups: List<ProgramRollupDto> = emptyList(),
            nightsUnavailable: Boolean = false,
        ): TrendsHistory {
            val ids = TrendsCompounds.unique(doses.sortedByDescending { it.second }.map { it.first })
            val epochs = doses.groupBy({ TrendsCompounds.key(it.first) }, { it.second })
            return TrendsHistory(
                compounds = ids,
                alignedNights = ids.mapNotNull { nights[it]?.aligned },
                doseEpochs = epochs, zone = zone, calibration = TrendsNights.calibration(days),
                finishedDays = days.mapNotNullTo(mutableSetOf()) { row ->
                    row.day.takeIf {
                        row.hrvMs?.isFinite() == true || row.restingHrBpm?.isFinite() == true ||
                            row.sleepMinutes?.isFinite() == true || row.recoveryPct?.isFinite() == true
                    }
                },
                programRollups = programRollups, biomarkerDeltas = biomarkerDeltas, nights = if (nightsUnavailable) {
                    ids.associateWith { TrendsNightDays(emptySet(), emptySet(), notLoaded = true) }
                } else nights.mapValues { it.value.days },
            )
        }
    }
}
