package com.noop.ui.journal

import android.content.Context
import androidx.compose.runtime.Immutable
import com.noop.biohack.BiohackStore
import com.noop.biohack.DOSE_CANNOT_BE_READ
import com.noop.biohack.DoseEvent
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.biohack.format.againstLimit
import com.noop.biohack.format.at
import com.noop.biohack.format.doses
import com.noop.biohack.format.hasItsColour
import com.noop.biohack.format.levelTitle
import com.noop.biohack.format.levelTitleAt
import com.noop.biohack.format.nowAt
import com.noop.biohack.format.onBoardRow
import com.noop.biohack.format.readout
import com.noop.biohack.format.peakAt
import com.noop.biohack.format.takenIn
import com.noop.biohack.logicalDayNow
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDoseInput
import com.noop.core.CoreBiohack
import com.noop.core.CoreBodyContext
import com.noop.core.CoreGooseWire
import com.noop.core.canRepeatDose
import com.noop.core.runCatchingCancellable
import com.noop.data.AdherenceSummaryDto
import com.noop.data.DueReads
import com.noop.data.DueSource
import com.noop.data.GooseStoreGateway
import com.noop.data.JournalStore
import com.noop.data.ProgramSummaryDto
import com.noop.ui.biohack.doseDay
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.components.GooseLevelCurve
import com.noop.ui.designsystem.components.GooseLevelMath
import com.noop.ui.designsystem.components.GooseLevelMeasure
import com.noop.ui.designsystem.components.GooseLevelPoint
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.curveColour
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.today.TodayCoreBase
import com.noop.ui.today.TodayCoreStream
import com.noop.ui.today.TodayLevels
import com.noop.ui.today.selectTodayCoreDoses
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Doses of one day, and the levels of a compound, as data. The numbers are the core's. The words are GooseFormatter's. The pages only put
// them in their places. The iPhone's twin is the part "A day of Doses" of `JournalModels.swift`: same names, same order, same answers.

/** One day as it was read. A day that could not be read whole is no day: the page then says that it did not load. */
@Immutable
internal class JournalDay(
    val date: LocalDate,
    val zone: ZoneId,
    val isToday: Boolean,
    /** When it was read. */
    val readAt: Long,
    val base: TodayCoreBase,
    /** What is on board now. For a day that is over, what was at its bedtime. */
    val substances: CoreGooseWire.CoreSubstancesSnapshot,
    /** Every compound there is, with the user's own half-lives. */
    val compounds: List<PkCompoundSpec>,
    val schedules: List<DoseSchedule>,
    val programs: List<ProgramSummaryDto>,
    val recipes: Int,
    val adherence: AdherenceSummaryDto?,
    /** The doses that reach into the day, and those of the months before it. */
    val doses: List<DoseEvent>,
    /** The core's choice of the curves that one plot draws. */
    val choice: CoreBiohack.LevelChoice,
    val levels: TodayLevels,
) {
    val bed: Long get() = base.core.bedtimeEpochSec

    fun spec(id: String): PkCompoundSpec? = JournalLevels.spec(id, compounds)
    /** The compound's whole name, as the library has it. Never its id. */
    fun name(id: String): String = spec(id)?.name ?: UNKNOWN
    fun mark(id: String): GooseMark = TodayLevels.mark(id, spec(id))

    companion object {
        /** For a compound that nothing here has a name for, as `CompoundName.unknown` in the core. */
        private const val UNKNOWN = "Unknown compound"

        /** Every compound's peak is that of the eight days before too, so the core needs all doses that reach into those (as the iPhone sends). */
        private fun allDoses(sent: List<PkDoseInput>, journal: List<DoseEvent>): List<PkDoseInput> =
            TodayCoreStream.mergeDoses(sent, journal.mapNotNull { dose -> runCatching { dose.toPkDoseInput() }.getOrNull() })

        suspend fun read(context: Context, date: LocalDate, zone: ZoneId): JournalDay = withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            val data = JournalStore.loadDosesDay(app, date, zone)
            val substances = checkNotNull(data.coreSubstances) { "The core gave no levels for $date" }
            val store = JournalStore.biohackStoreOrShut(app)
            val pk = data.snapshot24h
            val isToday = date == logicalDayNow(zone)
            // Today's own question to the core, with the same doses, meals, body and night, so both pages have the same curves.
            val sent = selectTodayCoreDoses(pk, store, date, zone, referenceEpochSec = data.nowEpochSec.takeIf { isToday })
            val river = allDoses(sent.river, data.allDoses)
            val inRiver = river.mapTo(HashSet()) { it.id }
            val low = pk.nocturnalNadir.rhrNadirOffsetHours?.let { hours -> pk.nocturnalNadir.sleepStartEpochSec?.plus((hours * 3_600).toLong()) }
            val base = checkNotNull(
                TodayCoreStream.load(
                    day = date, nowEpochSec = data.nowEpochSec, plannedBedtimeEpochSec = pk.plannedBedtimeEpochSec, doses = river,
                    externalRefIds = sent.externalRefIds, mealEpochsSec = pk.mealEpochsSec, schedules = pk.activeSchedules,
                    mainNight = runCatchingCancellable { GooseStoreGateway.readNightOfDayBlocking(date.toString())?.night }.getOrNull(),
                    nadirEpochSec = low, zone = zone, confirmations = sent.confirmations.filter { it.id !in inRiver }, compoundOverrides = pk.overrides.values.toList(),
                    customCompounds = store.listCustomCompounds(), body = CoreBodyContext.Body.of(pk.bodyContext),
                )?.let { TodayCoreStream.accepted(it, date) },
            ) { "The core gave no day for $date" }
            val levels = TodayLevels(base)
            JournalDay(
                date = date, zone = zone, isToday = isToday, readAt = data.nowEpochSec, base = base, substances = substances,
                compounds = pk.allCompounds, schedules = pk.activeSchedules, programs = data.journalCore.programs,
                recipes = data.journalCore.stackRecipes.size, adherence = data.journalCore.adherence,
                doses = (data.allDoses + pk.lookbackDoses).distinctBy { it.id }, choice = choice(base, levels, isToday, data.nowEpochSec),
                levels = levels,
            )
        }

        private suspend fun choice(base: TodayCoreBase, levels: TodayLevels, isToday: Boolean, now: Long): CoreBiohack.LevelChoice {
            val core = base.core
            val curves = core.channels.filter { levels[it.compoundId]?.let(JournalLevels::isOnPlot) == true }.map { channel ->
                CoreBiohack.LevelCurve(TodayLevels.canonical(channel.compoundId), channel.slot, FloatArray(channel.samples.size) { channel.samples[it] })
            }
            if (curves.isEmpty()) return CoreBiohack.LevelChoice(emptyList(), emptyList())
            return CoreBiohack.levelChoice(
                curves, core.windowStartEpochSec, core.windowEndEpochSec, moment = now.takeIf { isToday },
                figure = JournalLevels.limited(levels.all, core.bedtimeEpochSec)?.id ?: ClinicalCatalog.CAFFEINE.id,
            )
        }
    }
}

/** Levels over several days, each in the unit its compound is dosed in. */
@Immutable
internal class JournalLevels(val start: Long, val end: Long, val all: List<TodayLevels.Level>) {
    operator fun get(id: String): TodayLevels.Level? = TodayLevels.canonical(id).let { key -> all.firstOrNull { it.id == key } }

    companion object {
        private const val DAY = 86_400L

        /**
         * The core gives 512 levels for a span. That is too few for 90 days of a compound that is gone in a night, so it is asked for ten
         * days at a time, and never for more than twelve parts. [ids] are the compounds it is about.
         */
        suspend fun read(
            context: Context, day: JournalDay, from: LocalDate, ids: List<String>, to: LocalDate = day.date,
        ): JournalLevels = withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            val start = JournalStore.logicalDayRange(from, day.zone).first
            val end = JournalStore.logicalDayRange(to, day.zone).last + 1
            val part = maxOf(10 * DAY, (end - start + 11) / 12)
            val body = CoreBodyContext.forPk(app)
            val wanted = ids.map(TodayLevels::canonical).distinct()
            val points = wanted.associateWith { mutableListOf<GooseLevelPoint>() }
            var at = start
            while (at < end) {
                ensureActive()
                val until = minOf(end, at + part)
                val answer = CoreBiohack.snapshot24h(
                    CoreBiohack.Snapshot24hArgs(
                        dbPath = CoreBiohack.defaultDbPath(app), zone = CoreGooseWire.ZoneRecord.of(day.zone, Instant.ofEpochSecond(day.readAt)),
                        nowEpochSec = day.readAt, riverStartEpochSec = at, riverEndEpochSec = until, mealEpochsSec = day.base.mealEpochsSec, body = body,
                    ),
                )
                val rivers = answer.rivers.associateBy { TodayLevels.canonical(it.compoundId) }
                for ((id, line) in points) {
                    val samples = rivers[id]?.centralSamples
                    val count = samples?.size?.takeIf { it > 1 }
                    // A part without a curve is one where nothing of it was left. Two parts meet in one moment.
                    val steps = count ?: 2
                    for (index in 0 until steps) {
                        val moment = at + index * (until - at) / (steps - 1)
                        if (line.lastOrNull()?.at == moment) continue
                        val level = if (samples == null || count == null) 0.0 else samples[index].toDouble()
                        line += GooseLevelPoint(moment, level.takeIf { it.isFinite() })
                    }
                }
                at = until
            }
            JournalLevels(
                start, end,
                wanted.mapNotNull { id ->
                    val spec = day.spec(id)
                    val measure = spec?.let(::measure) ?: return@mapNotNull null
                    val factor = measure.fromCanonical
                    TodayLevels.Level(
                        id,
                        GooseLevelCurve(day.mark(id), day.name(id), measure, points.getValue(id).map { GooseLevelPoint(it.at, it.level?.times(factor)) }),
                        TodayLevels.limit(spec)?.let { it * factor },
                    )
                },
            )
        }

        fun spec(id: String, compounds: List<PkCompoundSpec>): PkCompoundSpec? {
            val key = TodayLevels.canonical(id)
            return compounds.firstOrNull { it.id == key || it.id.equals(id, ignoreCase = true) } ?: ClinicalCatalog.findByIdOrAlias(id)
        }

        /** A line of it is drawn. A level that stays on the base line has none, so it is no curve of this day. */
        fun isOnPlot(level: TodayLevels.Level): Boolean = GooseLevelMath.shares(level.curve.points, level.curve.top).any { it.share != null }

        /** Somebody can give this one a level. */
        fun hasCurve(spec: PkCompoundSpec?): Boolean = when (spec?.model) {
            null, is KineticModel.HomeostaticIntake, is KineticModel.TissueStore, is KineticModel.TissueSaturation -> false
            else -> true
        }

        /** What a level is written in. Null for a share of a strongest phase, which is no amount. */
        fun measure(spec: PkCompoundSpec): GooseLevelMeasure? = when (spec.model) {
            is KineticModel.SaturableEthanol -> GooseLevelMeasure.BloodAlcohol
            is KineticModel.PhaseEnvelope -> null
            else -> GooseLevelMeasure.Dose(spec.defaultDose.unit).takeIf { hasCurve(spec) }
        }

        /** A level the core solved in the unit [solvedIn], as every row writes it. A label that names no unit is never read as mg. */
        fun shown(level: Double, solvedIn: String, spec: PkCompoundSpec?): GooseShown {
            if (solvedIn.startsWith("%")) return GooseShown.Value(GooseFormatter.percent(level)).withReason()
            if (solvedIn == "g/dL") return GooseShown.Value(GooseFormatter.bloodAlcohol(level)).withReason()
            val solved = DoseUnit.fromCode(solvedIn) ?: return GooseShown.Missing(GooseMissing.NotLoaded)
            val unit = spec?.defaultDose?.unit?.takeIf { it.family == solved.family } ?: solved
            return GooseShown.Value(GooseFormatter.level(level * solved.toCanonicalFactor / unit.toCanonicalFactor, unit)).withReason()
        }

        /** Of the compounds with a limit, the one with the largest share of it at bed, as on Today's dial. */
        fun limited(all: List<TodayLevels.Level>, bed: Long): TodayLevels.Level? =
            all.filter { it.limit != null && GooseLevelMath.highest(it.curve.points) > 0 }.maxByOrNull { level ->
                val limit = level.limit?.takeIf { it > 0 } ?: return@maxByOrNull 0.0
                (GooseLevelMath.level(level.curve.points, bed) ?: 0.0) / limit
            }
    }
}

/** The core solves in mg, mL or IU, and alcohol in g/dL. */
private val GooseLevelMeasure.fromCanonical: Double
    get() = when (this) {
        is GooseLevelMeasure.Dose -> 1.0 / unit.toCanonicalFactor
        GooseLevelMeasure.BloodAlcohol -> 1.0
    }

/** A limit, which is an amount and no level, so it has no `est.` */
private fun GooseLevelMeasure.amount(number: Double): GooseReadout = when (this) {
    is GooseLevelMeasure.Dose -> GooseFormatter.amount(number, unit)
    GooseLevelMeasure.BloodAlcohol -> GooseFormatter.bloodAlcohol(number, estimated = false)
}

/** The figure over the plot. [status] is `Above 50 mg`, only for a compound with a limit that is over it. */
@Immutable
internal class JournalFigure(val label: String, val shown: GooseShown, val status: String? = null, val supporting: GooseSupporting? = null)

/** One compound on board, with its strip. */
@Immutable
internal class JournalLane(
    val id: String, val name: String, val mark: GooseMark, val shown: GooseShown, val detail: String?, val level: TodayLevels.Level?,
)

/** What the plot of Doses draws, and the names it leaves out. */
@Immutable
internal class JournalPlot(val curves: List<GooseLevelCurve>, val others: List<String>, val ownUnit: Boolean)

/** Doses of one day, as the core has them. [chosen] is the compound the user put in the plot alone, and [now] the present. */
@Immutable
internal class JournalDoses(val day: JournalDay, chosen: String?, val now: Long) {
    val isToday: Boolean get() = day.isToday
    val zone: ZoneId get() = day.zone
    val bed: Long get() = day.bed

    /** Nobody set a bedtime, and too few nights are known for a usual one. The page then says "at 23:00", and no plot has a beam for bed. */
    val isBedAssumed: Boolean get() = day.base.core.bedtimeAssumed != null
    val bedBeam: Long? get() = bed.takeIf { !isBedAssumed }
    val levels: TodayLevels get() = day.levels

    /** The moment the page is about: now, or the bedtime of a day that is over. */
    val moment: Long get() = if (isToday) now else bed

    /** Null for a compound that has no curve on this day. */
    val chosen: TodayLevels.Level? = chosen?.let { levels[it] }?.let(::named)
    private val drawn: List<TodayLevels.Level> = day.choice.drawn.mapNotNull { levels[it] }.map(::named)
    private val notDrawn: List<TodayLevels.Level> = day.choice.notDrawn.mapNotNull { levels[it] }.map(::named)

    /** The compound the figure is about. */
    val figureLevel: TodayLevels.Level? = this.chosen ?: JournalLevels.limited(levels.all, bed)?.let(::named) ?: drawn.firstOrNull()

    /** Every page of Journal says a compound's whole name. */
    private fun named(level: TodayLevels.Level) = TodayLevels.Level(level.id, level.curve.copy(name = day.name(level.id)), level.limit)

    // ---- The figure ----

    /** A compound with a limit, and one the user chose, stands there with what is left at bed. Any other with its level now. */
    val figure: JournalFigure
        get() {
            val level = figureLevel ?: return JournalFigure(bedTitle(), GooseShown.Missing(GooseMissing.NotLogged))
            val (measure, points) = level.curve.measure to level.curve.points
            val name = level.curve.name
            val left = if (level.id == ClinicalCatalog.CAFFEINE.id) day.base.core.caffeineAtBedtimeMg else GooseLevelMath.level(points, bed)
            val atBed = left?.let { GooseShown.Value(measure.readout(it)).withReason() } ?: GooseShown.Missing(GooseMissing.NotLoaded)
            val status = level.limit?.takeIf { (left ?: 0.0) > it }?.let { limit ->
                GooseFormatter.againstLimit(measure.amount(limit), isAbove = true)
            }
            val peak = GooseLevelMath.marked(points, now = null)
            if (!isToday) {
                return JournalFigure(
                    bedTitle(name), atBed, status,
                    peak?.let { GooseSupporting.Reading("Peak", GooseShown.Value(measure.readout(it.level ?: 0.0)), GooseFormatter.at(it.at, zone)) },
                )
            }
            val rightNow = levels.shown(level.id, now)?.let { GooseShown.Value(it).withReason() } ?: GooseShown.Missing(GooseMissing.NotLoaded)
            val peakLine = peak?.let { GooseFormatter.peakAt(measure.readout(it.level ?: 0.0), it.at, zone) }
            if (chosen == null && level.limit == null) {
                return JournalFigure(
                    GooseFormatter.levelTitle(now, atBed = false, zone, name), rightNow,
                    supporting = GooseSupporting.Reading(bedTitle(), atBed, peakLine),
                )
            }
            return JournalFigure(
                bedTitle(name), atBed, status,
                GooseSupporting.Reading(GooseFormatter.nowAt(now, zone), rightNow, peakLine),
            )
        }

    private fun bedTitle(compound: String? = null): String =
        if (isBedAssumed) GooseFormatter.levelTitleAt(bed, zone, compound) else GooseFormatter.levelTitle(bed, atBed = true, zone, compound)

    /** `Assumes 75 kg`, under a level of alcohol. */
    val weightAssumed: String? get() = day.substances.weightAssumed?.takeIf { figureLevel?.curve?.measure == GooseLevelMeasure.BloodAlcohol }

    // ---- The plot ----

    /** Every compound that a plot could draw, the drawn ones first. */
    val inPlot: List<TodayLevels.Level> get() = drawn + notDrawn
    val drawnCount: Int get() = drawn.size

    /**
     * The curves of the day, or those of several days ([span]): the same compounds in the same order. Under it stand only the names that
     * have a lane on the page: what was gone by then is in no list there.
     */
    fun plot(span: JournalLevels?): JournalPlot {
        fun curve(level: TodayLevels.Level) = if (span == null) level.curve else span[level.id]?.curve
        chosen?.let { return JournalPlot(listOfNotNull(curve(it)), emptyList(), ownUnit = true) }
        val curves = drawn.mapNotNull(::curve)
        val listed = day.substances.onBoard.mapTo(HashSet()) { TodayLevels.canonical(it.compoundId) }
        val others = notDrawn.filter { it.id in listed }.map { it.curve.name }
        return JournalPlot(curves, others, ownUnit = curves.size == 1 && others.isEmpty())
    }

    /** Why the plot of the page itself leaves this one out. */
    fun whyNotDrawn(level: TodayLevels.Level): String? {
        if (notDrawn.none { it.id == level.id }) return null
        val own = level.curve.mark.curveColour(GooseDarkTokens)
        val other = drawn.firstOrNull { it.curve.mark.curveColour(GooseDarkTokens) == own }
        return other?.let { GooseFormatter.hasItsColour(it.curve.name) } ?: "Four are drawn"
    }

    // ---- On board ----

    /** What is on board, those of the plot first, then the rest in the core's order. */
    val lanes: List<JournalLane>
        get() {
            val place = inPlot.withIndex().associate { it.value.id to it.index }
            return day.substances.onBoard.distinctBy { TodayLevels.canonical(it.compoundId) }.withIndex()
                .sortedBy { place[TodayLevels.canonical(it.value.compoundId)] ?: (place.size + it.index) }.map { lane(it.value) }
        }

    private fun lane(item: CoreGooseWire.CoreSubstancesSnapshot.OnBoard): JournalLane {
        val id = TodayLevels.canonical(item.compoundId)
        val level = levels[id]
        val last = day.doses.filter { TodayLevels.canonical(it.compoundId) == id && it.takenAtEpochSec <= moment }.maxByOrNull { it.takenAtEpochSec }
        val lastDay = last?.let { doseDay(it, zone) }
        val below = item.clearBelowEpochSec?.takeIf { isToday && it > now }
        // A level that some doses are missing from says so before anything else.
        val detail = item.dosesLeftOut?.text ?: GooseFormatter.onBoardRow(
            route = last?.recordedRoute, halfLifeHours = item.halfLifeHours,
            below = below?.let { level?.limit?.let { limit -> level.curve.measure.amount(limit) } }, belowAt = below,
            lastDose = lastDay?.takeIf { it != day.date }, zone = zone, today = day.date,
        )
        return JournalLane(
            id, day.name(id), day.mark(id),
            shown = levels.shown(id, moment)?.let { GooseShown.Value(it).withReason() }
                ?: JournalLevels.shown(item.activeNowCanonical, item.displayUnitLabel, day.spec(id)),
            detail = detail, level = level,
        )
    }

    /** The compounds that are almost gone, in one line. */
    val almostGone: String? get() = GooseFormatter.almostGone(day.substances.almostGoneIds.map { day.name(it) })

    // ---- Taken ----

    /** The doses of the day, by the clock where each was taken, the latest first. Those of one moment go by name, the same on every phone. */
    val taken: List<DoseEvent>
        get() = day.doses.filter { it.takenAtEpochSec <= now && doseDay(it, zone) == day.date }
            .sortedWith(compareByDescending<DoseEvent> { it.takenAtEpochSec }.thenBy { day.name(it.compoundId) }.thenBy { it.id })

    /** The latest dose that "Log again" can represent without losing its unit or inventing a route. */
    val last: DoseEvent?
        get() = lastRepeatable(day.doses, now)

    companion object {
        fun lastRepeatable(doses: List<DoseEvent>, now: Long): DoseEvent? =
            doses.filter { it.takenAtEpochSec <= now && it.canRepeatDose && !isOfAMeal(it) }.minWithOrNull(LATEST_FIRST)

        /** How many lanes stand before "Show 6 more". */
        const val FIRST = 8

        val LATEST_FIRST: Comparator<DoseEvent> = compareByDescending<DoseEvent> { it.takenAtEpochSec }.thenByDescending { it.id }

        /** The amount of a dose as it was typed, in the user's own words where it has those, or that it was not recorded. */
        fun amount(dose: DoseEvent): GooseReadout = when {
            dose.unreadable != null -> GooseReadout(listOf(GooseReadoutPart(DOSE_CANNOT_BE_READ)))
            else -> dose.journalQuantity?.readout ?: GooseFormatter.amount(if (dose.doseUnknown) null else dose.doseAmount, dose.doseUnit)
        }

        /** A dose that was worked out from a meal: it names something, and no slot of a program. It goes and comes back with that meal. */
        fun isOfAMeal(dose: DoseEvent): Boolean = dose.externalRefId?.startsWith("sched:") == false

        /** The core's share of the last 28 days: `92% in 28 days`. For fewer than four doses it gives none, and then both counts stand there. */
        fun takenInMonth(summary: AdherenceSummaryDto, today: LocalDate): String {
            val first = today.minusDays(MONTH - 1L).toString()
            // One of today still to be taken counts once the day is over.
            val counted = summary.days.filter { it.dayIso >= first && it.dayIso <= today.toString() }
            val taken = counted.sumOf { it.takenCount }
            val due = counted.sumOf { if (it.dayIso == today.toString()) it.takenCount else it.dueCount }
            return if (summary.adherence28dPct == null && due == 0) "None" else GooseFormatter.takenIn(MONTH, taken, due, summary.adherence28dPct)
        }

        private const val MONTH = 28
    }
}

/** The next dose of a running program. */
@Immutable
internal class JournalComing(
    /** The slot of the first dose in it. */
    val id: String,
    /** The program's name, or its compound's where the two are one. */
    val title: String,
    /** Only for a dose that stands under its compound's own name. */
    val compoundId: String?,
    val at: Long,
    val amounts: List<GooseReadout>,
    val programId: String?,
    /** It is one dose of today, which can be taken already. */
    val isOfToday: Boolean,
) {
    /** One amount, or how many doses. */
    val shown: GooseReadout get() = amounts.singleOrNull() ?: GooseFormatter.doses(amounts.size)

    companion object {
        /** The first dose of each schedule that is still to come after [now]. One that was taken early or skipped is not. */
        fun next(slots: List<CoreBiohack.DaySlotWire>, now: Long): List<CoreBiohack.DaySlotWire> =
            slots.filter { it.result == CoreBiohack.SlotResultCode.comingUp && it.dueAtSec > now }
                .groupBy { it.scheduleId }.values.map { ofOne -> ofOne.minBy { it.dueAtSec } }
    }
}

/** A dose that was due at [dueAt]. */
@Immutable
internal class JournalSlot(val slotKey: String, val compoundId: String, val amount: GooseReadout, val dueAt: Long)

/** What became of the doses that were due on a day: [late] are those that were taken late, by the id of the dose. */
@Immutable
internal class JournalUntaken(val missed: List<JournalSlot>, val skipped: List<JournalSlot>, val late: Map<String, JournalSlot> = emptyMap()) {
    companion object {
        fun of(slots: List<CoreBiohack.DaySlotWire>): JournalUntaken {
            fun slot(of: CoreBiohack.DaySlotWire) = JournalSlot(of.slotKey, of.compoundId, amount(of), of.dueAtSec)
            fun all(result: CoreBiohack.SlotResultCode) = slots.filter { it.result == result }
            return JournalUntaken(
                all(CoreBiohack.SlotResultCode.missed).map(::slot), all(CoreBiohack.SlotResultCode.skipped).map(::slot),
                all(CoreBiohack.SlotResultCode.takenLate).mapNotNull { one -> one.doseId?.let { it to slot(one) } }.toMap(),
            )
        }
    }
}

/** What Doses shows of its day that the day itself does not carry. Each has its own answer: a read that failed did not find nothing. */
@Immutable
internal class JournalReads(
    /** The day these are of. Another day's never stand. */
    val date: LocalDate? = null,
    val untaken: RecoveryRead<JournalUntaken> = RecoveryRead.Loading,
    /** The soonest first. Only of today. */
    val comingUp: RecoveryRead<List<JournalComing>> = RecoveryRead.Loading,
    val programsRunning: RecoveryRead<Int> = RecoveryRead.Loading,
    val vialsInUse: RecoveryRead<Int> = RecoveryRead.Loading,
    val bloodMarkers: RecoveryRead<Int> = RecoveryRead.Loading,
) {
    companion object {
        /** How far ahead the next dose of a program is looked for. */
        private const val DAYS_AHEAD = 21L
        private const val DAYS_FAR_AHEAD = 400L

        suspend fun read(context: Context, day: JournalDay): JournalReads {
            val app = context.applicationContext ?: context
            val due = DueReads.source(app, day.zone)
            return JournalReads(
                date = day.date,
                untaken = RecoveryRead.of { untaken(JournalStore.biohackStoreOrShut(app), day) },
                comingUp = RecoveryRead.of { if (day.isToday) comingUp(JournalStore.biohackStoreOrShut(app), day) else emptyList() },
                programsRunning = RecoveryRead.of { running(day, due) },
                vialsInUse = RecoveryRead.of {
                    CoreBiohack.vialLots(
                        CoreBiohack.VialLotsArgs(
                            dbPath = CoreBiohack.defaultDbPath(app), nowEpochSec = day.readAt,
                            zone = CoreGooseWire.ZoneRecord.of(day.zone, Instant.ofEpochSecond(day.readAt)),
                        ),
                    ).openLotIds.size
                },
                bloodMarkers = RecoveryRead.of { JournalStore.biohackStoreOrShut(app).listBiomarkerPanels().size },
            )
        }

        /** What the core says became of every dose that was due on the day (`biohack.daySlots`). */
        private fun untaken(store: BiohackStore, day: JournalDay): JournalUntaken = JournalUntaken.of(
            store.daySlots(day.date.toString(), day.date.toString(), day.readAt).slots,
        )

        /** How many programs have started, are not paused and are not over. The core has a step only for those. */
        private suspend fun running(day: JournalDay, due: DueSource): Int {
            val states = DueReads.day(due.at(day.readAt), day.compounds).states
            return day.schedules.filter { it.id in states && (it.endEpochSec ?: Long.MAX_VALUE) > day.readAt }.distinctBy { it.programId ?: it.id }.size
        }

        /**
         * The next dose of each running program, which is neither due nor taken early nor skipped, by the core's own list. Doses of one
         * program that fall together are one row. A pause has no next dose.
         */
        private fun comingUp(store: BiohackStore, day: JournalDay): List<JournalComing> {
            val running = day.schedules.filter { (it.endEpochSec ?: Long.MAX_VALUE) > day.readAt }.associateBy { it.id }
            fun next(days: Long) = JournalComing.next(store.daySlots(day.date.toString(), day.date.plusDays(days).toString(), day.readAt).slots, day.readAt)
                .filter { it.scheduleId in running }
            // A cycle can have weeks off, so it looks further only when it has to.
            val soon = next(DAYS_AHEAD)
            val slots = if (soon.size == running.size) soon else next(DAYS_FAR_AHEAD)
            return slots.groupBy { it.programId ?: it.scheduleId }.values.map { group ->
                val at = group.minOf { it.dueAtSec }
                val doses = group.filter { it.dueAtSec == at }.sortedBy { it.scheduleId }
                val slot = doses.first()
                val program = day.programs.firstOrNull { it.id == slot.programId }?.title
                val compound = day.name(slot.compoundId)
                val isItsCompounds = doses.size == 1 && (program ?: compound) == compound
                JournalComing(
                    id = slot.slotKey, title = if (isItsCompounds) compound else program ?: doses.joinToString(", ") { day.name(it.compoundId) },
                    compoundId = if (isItsCompounds) TodayLevels.canonical(slot.compoundId) else null, at = at,
                    amounts = doses.map(::amount), programId = slot.programId, isOfToday = doses.size == 1 && slot.dayIso == day.date.toString(),
                )
            }.sortedWith(compareBy({ it.at }, { it.title }))
        }
    }
}

/** The amount that was due. */
private fun amount(slot: CoreBiohack.DaySlotWire): GooseReadout = GooseFormatter.amount(slot.amount, DoseUnit.valueOf(slot.unit.name))
