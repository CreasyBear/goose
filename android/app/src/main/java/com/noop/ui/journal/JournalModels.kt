package com.noop.ui.journal

import com.noop.biohack.format.GooseReadoutPart
import com.noop.biohack.format.GooseMissing
import com.noop.core.runCatchingCancellable
import com.noop.core.CoreCompoundPlaces
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.levelUnitLabel
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.takesSite
import com.noop.data.AdherenceDayDto
import com.noop.data.AdherenceSummaryDto
import com.noop.data.GoldenSnapshotContract
import com.noop.data.InjectionSiteCode
import com.noop.data.ProgramKindCode
import com.noop.data.ProgramRollupDto
import com.noop.data.ProgramSummaryDto
import com.noop.data.SchedulePhaseDay
import com.noop.data.SiteRotationRingDto
import com.noop.data.SiteRotationStatusDto
import com.noop.data.VialBenchLotCardDto
import com.noop.domain.UnitFormatter
import com.noop.prefs.UnitSystem
import com.noop.ui.designsystem.AdherenceGridSpec
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.CompositePlotSpec
import com.noop.ui.designsystem.DueStackRowSpec
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseLevelFormat
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.LegibleInk
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ProgramCardSpec
import com.noop.ui.designsystem.RulerScale
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.instruments.AdherenceHeatmapSpec
import com.noop.ui.designsystem.instruments.HeatmapCellState
import com.noop.ui.designsystem.instruments.PhosphorCurveSpec
import com.noop.ui.designsystem.instruments.PhosphorRiverMode
import com.noop.ui.designsystem.instruments.PhosphorRiverSpec
import com.noop.ui.designsystem.instruments.ProgramHorizonMarkerSpec
import com.noop.ui.designsystem.instruments.ProgramHorizonSpec
import com.noop.ui.designsystem.instruments.ProgramPhaseBandSpec
import com.noop.ui.designsystem.instruments.ProgramPhaseKind
import com.noop.ui.designsystem.instruments.SiteMatrixSpec
import com.noop.ui.designsystem.instruments.SiteZoneSpec
import com.noop.ui.capture.exactAmountText
import com.noop.ui.designsystem.normalize
import com.noop.ui.today.loggedByHandLine
import org.json.JSONArray
import org.json.JSONObject
import com.noop.ui.today.TodayCaffeineAtBed
import com.noop.ui.today.TodayDialLogic
import com.noop.ui.today.TodayDialSources
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt
import com.noop.data.AdherenceState as CoreAdherenceCode
import com.noop.ui.designsystem.AdherenceState as GridState

/**
 * Door 2 (`Journal`) as data: the Android mirror of iOS `JournalDoorModels.swift`. What the Doses `Now` and `Programs`
 * pages, the Vial Bench, the adherence calendar and Behaviours draw, projected from one source-neutral [JournalSource].
 *
 * Nothing here solves a curve, a titration step or a vial. Every number is a Core field (`SubstancesSnapshot.onBoard`,
 * `PkOverlaySnapshot`, `InventoryLotStatus`, `AdherenceCalendarSnapshot`, `ProgramResponseRollup`) copied or formatted.
 * The projections are pure, so `JournalContractTest` checks them against the golden fixtures without a window.
 */
internal object JournalPage {

    /** One compound on board now, as the Core reported it. */
    data class OnBoardLevel(
        val compoundId: String,
        val unitLabel: String,
        val activeNowCanonical: Double,
        /** The compound's own peak over the window: the meter's full scale. Null where the Core has no curve. */
        val peakCanonical: Double?,
        val halfLifeHours: Double?,
        val clearBelowEpochSec: Long?,
        /** The core's words for the doses that are not in this level. */
        val leftOutText: String? = null,
    )

    /**
     * Every compound's level as a share of its own peak (`PkOverlaySnapshot`), each on the clock it was sampled on.
     * [Curve.peakCanonical] is the level 100 % stands for, in the compound's display unit; null where it is not known.
     */
    data class OverlayCurves(val curves: List<Curve>) {
        data class Curve(
            val compoundId: String,
            val epochsSec: List<Long>,
            val percentOfPeak: List<Double>,
            val peakCanonical: Double? = null,
        )
    }

    /** How many lines the river draws at once, so each can be told from the next. */
    /** Why a compound with a curve is not on the plot, when the core's choice left it out. */
    const val NOT_IN_PLOT = "not in this plot"
    const val NO_LEVEL = "no level"

    /** A compound the river does not draw, and why. */
    data class RiverLeftOff(val compoundId: String, val reason: String)

    data class RiverSelection(val drawn: List<String>, val leftOff: List<RiverLeftOff>)

    /** Every compound with a curve for the day: the Core's own channels, then the ones fetched on request. */
    private fun riverChannels(src: JournalSource, extraChannels: Map<String, List<Float>>): List<Pair<String, List<Float>>> {
        val core = src.dayCore?.channels.orEmpty().map { canonical(it.compoundId) to it.rawCanonicalSamples }
        val present = core.map { it.first }.toSet()
        return (core + extraChannels.map { (id, samples) -> canonical(id) to samples }.filter { it.first !in present })
            .filter { it.second.size >= 2 }.distinctBy { it.first }
    }

    /** The curves the page holds, as the core's choice takes them. */
    fun levelCurves(src: JournalSource, extraChannels: Map<String, List<Float>> = emptyMap()): List<CoreBiohack.LevelCurve> {
        val day = src.dayCore?.channels.orEmpty().associateBy { canonical(it.compoundId) }
        return riverChannels(src, extraChannels).map { (id, raw) ->
            val channel = day[id]
            val shares = channel?.shares?.takeIf { it.isNotEmpty() } ?: run {
                // A curve fetched on request comes as levels, without its shares.
                val highest = raw.filter { it.isFinite() }.maxOrNull()?.takeIf { it > 0f } ?: 1f
                raw.map { it / highest }
            }
            CoreBiohack.LevelCurve(id, channel?.slot ?: CoreCompoundPlaces.current[id] ?: 0, shares.toFloatArray())
        }
    }

    /**
     * The core's choice of what one plot draws (`biohack.levelChoice`): the page's figure is the compound the wearer
     * asked for last. Null when the core could not say.
     */
    suspend fun levelChoice(
        src: JournalSource,
        extraChannels: Map<String, List<Float>> = emptyMap(),
        pinnedCompoundIds: List<String> = emptyList(),
    ): CoreBiohack.LevelChoice? {
        val core = src.dayCore ?: return null
        return runCatchingCancellable {
            CoreBiohack.levelChoice(
                levelCurves(src, extraChannels), core.windowStartEpochSec,
                maxOf(core.windowEndEpochSec, core.windowStartEpochSec + 1L),
                moment = src.nowEpochSec.takeIf { src.levelAtEpochSec == null },
                figure = pinnedCompoundIds.firstOrNull()?.let(::canonical),
            )
        }.getOrNull()
    }

    /**
     * What the chart draws, in either mode, and every compound of the day it does not draw with the reason. A
     * highlighted compound is drawn alone. Otherwise [choice], the core's, says which and in what order.
     */
    fun riverSelection(
        src: JournalSource,
        extraChannels: Map<String, List<Float>> = emptyMap(),
        focusedCompoundId: String? = null,
        choice: CoreBiohack.LevelChoice? = null,
    ): RiverSelection {
        val ids = riverChannels(src, extraChannels).map { it.first }
        val focused = focusedCompoundId?.let(::canonical)?.takeIf { it in ids }
        val drawn = if (focused != null) listOf(focused) else choice?.drawn?.map(::canonical)?.filter { it in ids }.orEmpty()
        val undrawnReason = when {
            focused != null -> "another is highlighted"
            choice == null -> GooseMissing.NotLoaded.text.lowercase(Locale.US)
            else -> NOT_IN_PLOT
        }
        val withoutLevel = src.withoutLevelIds.map(::canonical).distinct()
        val leftOff = ids.filter { it !in drawn }.map { RiverLeftOff(it, undrawnReason) } +
            onBoardIds(src).filter { it !in ids && it !in withoutLevel }.map { RiverLeftOff(it, "no curve sampled") } +
            withoutLevel.filter { it !in ids }.map { RiverLeftOff(it, NO_LEVEL) }
        return RiverSelection(drawn, leftOff)
    }

    /** Core-21 **GoosePhosphorRiver** spec for both `Overlay` (`v0.2.2`) and `StackedLanes` (`s24v2`) modes. */
    fun phosphorRiverSpec(
        src: JournalSource,
        mode: PhosphorRiverMode,
        tokens: GooseTokens,
        extraChannels: Map<String, List<Float>> = emptyMap(),
        focusedCompoundId: String? = null,
        choice: CoreBiohack.LevelChoice? = null,
    ): PhosphorRiverSpec? {
        val core = src.dayCore ?: return null
        val start = core.windowStartEpochSec
        val end = maxOf(core.windowEndEpochSec, start + 1L)
        val spanHours = ((end - start).toDouble() / 3_600.0).toFloat().coerceAtLeast(1f)
        val merged = riverChannels(src, extraChannels).toMap()
        // Chosen once, before the drawing mode is looked at: Curves and River show the same compounds.
        val drawn = riverSelection(src, extraChannels, focusedCompoundId, choice).drawn
        if (drawn.isEmpty()) return null
        val visible = drawn.map { it to merged.getValue(it) }
        val onBoardById = src.onBoard.associateBy { canonical(it.compoundId) }
        val semaCount = visible.count { it.first == "semaglutide_oral" || it.first == "semaglutide_sc" }
        val curves = visible.mapIndexed { idx, (cid, raw) ->
            val n = raw.size
            val samples = raw.mapIndexed { i, v ->
                val hr = (i.toFloat() / (n - 1).coerceAtLeast(1)) * spanHours
                hr to v.takeIf { it.isFinite() }
            }
            val level = onBoardById[cid]
            val readout = if (level != null) levelReadout(level, src).text else GooseFormatter.noValue
            val legendLabel = when (cid) {
                "semaglutide_oral", "semaglutide_sc" -> if (semaCount == 1) "Sema" else shortName(cid)
                else -> shortName(cid)
            }
            val ceiling = (0.92f - (idx % 4) * 0.14f).coerceAtLeast(0.36f)
            PhosphorCurveSpec(
                id = cid,
                label = legendLabel,
                readout = readout,
                color = GooseCompoundColors.forCompound(cid, tokens),
                samples = samples,
                peakCeilingFraction = ceiling,
            )
        }
        val nowHour = ((src.nowEpochSec - start).toDouble() / 3_600.0).toFloat().takeIf { it in 0f..spanHours }
        val bedHour = ((core.bedtimeEpochSec - start).toDouble() / 3_600.0).toFloat().takeIf { it in 0f..spanHours }
        val bedHero = bedHero(src)
        val gapStart = nowHour?.takeIf { it < spanHours }
        val gapMinutes = gapStart?.let { ((spanHours - it) * 60f).roundToInt() } ?: 0
        return PhosphorRiverSpec(
            id = "door2.phosphor.${mode.name.lowercase(Locale.US)}",
            spoken = "${GooseFormatter.compounds(curves.size)} on ${if (mode == PhosphorRiverMode.Overlay) "phosphor overlay" else "stacked river lanes"}",
            mode = mode,
            curves = curves,
            domainEndHour = spanHours,
            nowHour = nowHour,
            nowLabel = "NOW",
            nowAxisLabel = JournalFormat.clock(src.nowEpochSec, src.zone),
            bedHour = bedHour,
            // The headline's own number, on an open night too: one amount at bed, wherever it is printed.
            bedLabel = bedHero?.let { "bed · ${it.amount} ${it.unit}" } ?: "bed · — mg",
            bedAxisLabel = JournalFormat.clock(core.bedtimeEpochSec, src.zone),
            gapStartHour = gapStart,
            gapEndHour = if (gapStart != null) spanHours else null,
            gapTag = if (gapMinutes > 0) "${gapMinutes}m" else "",
            showLegend = true,
            axisTicks = listOf(2f to "06:00", 8f to "12:00", 14f to "18:00"),
            height = if (mode == PhosphorRiverMode.StackedLanes) (curves.size.coerceIn(2, 6) * 44).dp else 208.dp,
            maxFocusedCurves = curves.size,
            whisperOmittedCurves = false,
            omittedSummary = "",
        )
    }

    /** Core-21 **AdherenceHeatmapSpec** (`7×13` 9-state heatmap) from the Core adherence calendar. */
    fun adherenceHeatmapSpec(
        summary: AdherenceSummaryDto?,
        restoredDays: Set<String> = emptySet(),
        gapDays: Set<String> = emptySet(),
        columns: Int = 13,
        rows: Int = 7,
        selectedDay: LocalDate? = null,
        fillWidth: Boolean = false,
    ): Pair<AdherenceHeatmapSpec, List<LocalDate>>? {
        if (summary == null) return null
        val days = summary.days.sortedBy { it.dayIso }
        if (days.isEmpty()) return null
        val total = columns * rows
        val explicitByIso = days.associateBy { it.dayIso }
        val (windowDates, cells) = if (days.size >= total) {
            val window = days.takeLast(total)
            window.map { LocalDate.parse(it.dayIso) } to window.map { day ->
                heatmapStateForDay(day, restoredDays, gapDays)
            }
        } else {
            val endDate = runCatching { LocalDate.parse(summary.toDayIso) }.getOrNull()
                ?: LocalDate.parse(days.last().dayIso)
            val fromDate = runCatching { LocalDate.parse(summary.fromDayIso) }.getOrNull()
                ?: endDate.minusDays((total - 1).toLong())
            val startDate = endDate.minusDays((total - 1).toLong())
            val fullDates = (0 until total).map { startDate.plusDays(it.toLong()) }
            val fullCells = fullDates.map { date ->
                val iso = date.toString()
                val explicit = explicitByIso[iso]
                when {
                    iso in restoredDays -> HeatmapCellState.RESTORED
                    iso in gapDays -> HeatmapCellState.GAP
                    explicit != null -> heatmapStateForDay(explicit, restoredDays, gapDays)
                    date.isAfter(endDate) -> HeatmapCellState.FUTURE
                    date.isBefore(fromDate) -> HeatmapCellState.SKIPPED
                    else -> HeatmapCellState.GAP
                }
            }
            fullDates to fullCells
        }
        val selectedIndex = selectedDay?.let { sel -> windowDates.indexOf(sel).takeIf { it >= 0 } }
        val taken = takenCount(summary)
        return AdherenceHeatmapSpec(
            id = "door2.adherence.heatmap",
            spoken = "90 day adherence heatmap, $taken of ${summary.totalDueItems} taken",
            columns = columns,
            rows = rows,
            cells = cells,
            showLegend = true,
            selectedIndex = selectedIndex,
            fillWidth = fillWidth,
        ) to windowDates
    }

    /** Real adherence heatmap only — returns null when Core has no adherence data (zero synthetic fallback). */
    fun programHorizonHeatmapSpec(
        summary: AdherenceSummaryDto?,
        restoredDays: Set<String> = emptySet(),
        gapDays: Set<String> = emptySet(),
        columns: Int = 13,
        rows: Int = 7,
        selectedDay: LocalDate? = null,
        fillWidth: Boolean = false,
    ): Pair<AdherenceHeatmapSpec, List<LocalDate>>? =
        adherenceHeatmapSpec(summary, restoredDays, gapDays, columns, rows, selectedDay, fillWidth)

    private fun heatmapStateForDay(
        day: AdherenceDayDto,
        restoredDays: Set<String>,
        gapDays: Set<String>,
    ): HeatmapCellState = when {
        day.dayIso in restoredDays -> HeatmapCellState.RESTORED
        day.dayIso in gapDays -> HeatmapCellState.GAP
        day.stateCode == CoreAdherenceCode.COMPLETE -> HeatmapCellState.COMPLETE
        day.stateCode == CoreAdherenceCode.PARTIAL -> HeatmapCellState.PARTIAL
        day.stateCode == CoreAdherenceCode.MISSED -> HeatmapCellState.MISSED
        day.stateCode == CoreAdherenceCode.SKIPPED -> HeatmapCellState.SKIPPED
        day.stateCode == CoreAdherenceCode.CYCLE_OFF -> HeatmapCellState.CYCLE_OFF
        day.stateCode == CoreAdherenceCode.CLEAN_WASHOUT -> HeatmapCellState.WASHOUT
        day.stateCode == CoreAdherenceCode.FUTURE_PLANNED -> HeatmapCellState.FUTURE
        else -> HeatmapCellState.GAP
    }

    private val sixZoneOrder = listOf(
        InjectionSiteCode.ABDOMEN_UR to "UR",
        InjectionSiteCode.ABDOMEN_UL to "UL",
        InjectionSiteCode.ABDOMEN_LR to "LR",
        InjectionSiteCode.ABDOMEN_LL to "LL",
        InjectionSiteCode.RIGHT_QUAD to "RQ",
        InjectionSiteCode.LEFT_QUAD to "LQ",
    )

    /** Core-21 **SiteMatrixSpec** (6-zone Braun/Slava `R / L` coordinate matrix; zero raw enum names). */
    fun siteMatrixSpec(
        status: SiteRotationStatusDto?,
        allowedSites: List<InjectionSiteCode> = sixZoneOrder.map { it.first },
        selectedSite: InjectionSiteCode? = null,
    ): SiteMatrixSpec {
        val cooldown = status?.cooldownDays ?: 7
        val rec = selectedSite ?: status?.recommendedSite
        val activeSet = allowedSites.toSet()
        val zones = sixZoneOrder
            .filter { activeSet.isEmpty() || it.first in activeSet }
            .map { (site, code) ->
                val days = status?.daysSinceBySite?.get(site.name)?.coerceAtLeast(0)
                val ready = days != null && days >= cooldown
                SiteZoneSpec(
                    code = code,
                    label = siteLabel(site),
                    daysSinceLast = days,
                    cooldownDays = cooldown,
                    isReady = ready,
                    isRecommended = site == rec && ready,
                )
            }
        val recText = rec?.let(::siteLabel) ?: "none"
        return SiteMatrixSpec(
            id = "door2.site_matrix",
            spoken = "Six-zone injection site rotation matrix, recommended $recText",
            zones = zones,
        )
    }

    /** Resolves a 2-letter matrix code (`UR`, `UL`, `LR`, `LL`, `RQ`, `LQ`) back to [InjectionSiteCode]. */
    fun siteFromCode(code: String): InjectionSiteCode? =
        sixZoneOrder.firstOrNull { it.second.equals(code, ignoreCase = true) }?.first

    /** Helper mapping a `SiteRotationRingDto` onto [SiteRotationStatusDto] for [siteMatrixSpec]. */
    fun ringToStatus(ring: SiteRotationRingDto): SiteRotationStatusDto = SiteRotationStatusDto(
        recommendedSite = ring.recommendedSite,
        lastUsedSite = ring.lastUsedSite,
        daysSinceBySite = ring.daysSinceBySite,
        cooldownDays = ring.cooldownDays,
        isCooldownSatisfied = ring.isCooldownSatisfied,
        candidateOrder = ring.candidateOrder,
        reason = ring.reason,
    )

    /**
     * Encodes confirmed [com.noop.biohack.DoseEvent]s into Swift `GooseDoseRecord` JSON array for `programHorizonDraftPreview`,
     * with all that Kotlin knows of a dose. A dose keeps its own clock, its step and "amount not known".
     */
    fun dosesToCoreJson(doses: List<com.noop.biohack.DoseEvent>): JSONArray = JSONArray(
        doses.map { d ->
            JSONObject()
                .put("id", d.id)
                .put("compoundId", d.compoundId)
                .put("amount", d.doseAmount)
                .put("unit", d.doseUnit.name)
                .put("takenAtEpochSec", d.takenAtEpochSec)
                .put("route", d.route.name)
                .put("formulation", d.formulation.name)
                .apply {
                    d.scheduleId?.let { put("scheduleId", it) }
                    d.externalRefId?.let { put("externalRefId", it) }
                    d.overrideHalfLifeHours?.let { put("overrideHalfLifeHours", it) }
                    d.scheduleStepIndex?.let { put("scheduleStepIndex", it) }
                    d.utcOffsetSeconds?.let { put("utcOffsetSeconds", it) }
                    d.heldMg?.let { put("heldMg", it) }
                    if (d.doseUnknown) put("doseUnknown", true)
                    if (d.unreadable != null) put("unreadable", true)
                }
                .put("fedState", d.fedState.name)
        },
    )

    /** Builds Core-21 [ProgramHorizonSpec] (`84d`, solid past + dashed future + `ON / CYCLE_OFF / WASHOUT` bands + missed-slot dip). */
    fun programHorizonSpecFromPreview(
        id: String,
        title: String,
        preview: CoreBiohack.ProgramHorizonDraftPreviewResponse,
        asOfEpochSec: Long,
        zone: ZoneId,
        /** The saved schedule's on, off and washout days from the core. A draft has none: its preview does not say. */
        phaseDays: List<SchedulePhaseDay> = emptyList(),
        missedDipValues: List<Pair<Float, Float>> = emptyList(),
        markers: List<ProgramHorizonMarkerSpec> = emptyList(),
        curveColor: Color? = null,
    ): ProgramHorizonSpec? {
        val samples = GoldenSnapshotContract.samples(preview.centralSamples)
        if (preview.epochs.size < 2 || samples.size != preview.epochs.size) return null
        val startSec = preview.startEpochSec
        val totalDays = ((preview.endEpochSec - startSec).toDouble() / 86_400.0).toFloat().coerceAtLeast(1f)
        val nowDay = ((asOfEpochSec - startSec).toDouble() / 86_400.0).toFloat().coerceIn(0f, totalDays)
        val past = ArrayList<Pair<Float, Float>>()
        val future = ArrayList<Pair<Float, Float>>()
        for (i in preview.epochs.indices) {
            val day = ((preview.epochs[i] - startSec).toDouble() / 86_400.0).toFloat().coerceIn(0f, totalDays)
            val v = samples[i].takeIf { it.isFinite() && it >= 0f } ?: continue
            if (preview.isProjectedFlags.getOrElse(i) { preview.epochs[i] > asOfEpochSec }) {
                future.add(day to v)
            } else {
                past.add(day to v)
            }
        }
        // Connect solid past and dashed future seamlessly across the `now` boundary.
        if (past.isNotEmpty() && future.isNotEmpty()) {
            future.add(0, past.last())
        }
        if (past.size < 2 && future.size < 2) return null
        val startDate = JournalFormat.bioDay(startSec, zone)
        val endDate = JournalFormat.bioDay(preview.endEpochSec, zone)
        val bands = horizonBands(phaseDays, startDate, totalDays)
        return ProgramHorizonSpec(
            id = id,
            spoken = "$title ${totalDays.roundToInt()} day horizon" + DoseUnit.fromCode(preview.displayUnit)
                ?.let { ", peak ${GooseFormatter.level(preview.overallPeakCanonical, it).spoken}" }.orEmpty(),
            totalDays = totalDays,
            nowDay = nowDay,
            pastValues = past,
            futureValues = future,
            missedDipValues = missedDipValues,
            phaseBands = bands,
            markers = markers,
            curveColor = curveColor,
            startLabel = JournalFormat.monthDay(startDate),
            centerLabel = if (markers.isNotEmpty()) "Restored" else "",
            endLabel = JournalFormat.monthDay(endDate),
        )
    }

    /** Runs of on, off and washout days, in days from the horizon's first. */
    private fun horizonBands(days: List<SchedulePhaseDay>, first: LocalDate, totalDays: Float): List<ProgramPhaseBandSpec> {
        val out = mutableListOf<ProgramPhaseBandSpec>()
        for (d in days) {
            val at = java.time.temporal.ChronoUnit.DAYS.between(first, d.day).toFloat()
            if (at < 0f || at >= totalDays) continue
            val (label, kind) = when (d.kind) {
                CoreBiohack.ScheduleDayKind.ON_DAY -> "ON" to ProgramPhaseKind.ON
                CoreBiohack.ScheduleDayKind.CYCLE_OFF -> "CYCLE_OFF" to ProgramPhaseKind.CYCLE_OFF
                CoreBiohack.ScheduleDayKind.WASHOUT -> "WASHOUT" to ProgramPhaseKind.WASHOUT
            }
            val end = (at + 1f).coerceAtMost(totalDays)
            val last = out.lastOrNull()
            if (last != null && last.kind == kind && last.endDay == at) out[out.lastIndex] = last.copy(endDay = end)
            else out += ProgramPhaseBandSpec(at, end, label, kind)
        }
        return out
    }

    /** A scored vial or supply lot (`InventoryLotStatus`). A figure the Core did not score is null, never guessed. */
    data class Lot(
        val id: String,
        val compoundId: String,
        val label: String,
        val unitLabel: String,
        val remainingAmount: Double,
        val initialAmount: Double?,
        /** Per mL, in [strengthUnit]. */
        val strengthPerMl: Double?,
        val remainingDoses: Int?,
        val u100UnitsPerDose: Double?,
        /** The last day it can be used, as the core has it: a day, never worked out from a moment. */
        val lastDayIso: String?,
        val depletionDayIso: String?,
        val isLow: Boolean,
        val isEmpty: Boolean,
        val isExpired: Boolean,
        val strengthUnit: DoseUnit = DoseUnit.MG,
    )

    /** A Core due group: one or more doses taken together. */
    data class DueStack(
        val id: String,
        val title: String,
        val dueAtEpochSec: Long?,
        val dueLabel: String?,
        val items: List<Item>,
        /** The core's phase of the group's doses; null for a schedule with no slot today. */
        val phase: CoreBiohack.DueSlotPhase? = null,
    ) {
        data class Item(
            val compoundId: String,
            val name: String,
            val amount: Double,
            val unit: String,
            val route: Route?,
            val site: InjectionSiteCode?,
            /** The vial Take draws from and how much, or that there is more than one. */
            val vial: String? = null,
            val loggedByHand: List<com.noop.data.LoggedByHandDto> = emptyList(),
        )
    }

    /** A logged dose, verbatim. */
    data class LoggedDose(
        val id: String,
        val compoundId: String,
        val amount: Double?,
        val unit: String,
        val takenAtEpochSec: Long,
        val route: Route?,
        /** The wearer logged it without knowing the amount, so no level can come from it. */
        val unrecorded: Boolean = false,
        /** The offset of the clock it was logged on, when the store kept one. */
        val utcOffsetSeconds: Int? = null,
    )

    /** A schedule outside any Core program (live), with the step the presenter says is current. */
    data class ScheduleFacts(
        val id: String,
        val compoundId: String,
        val stepCount: Int,
        val currentStepLabel: String?,
        val intervalHours: Double,
        /** `2 of 4 doses logged`: how far this step is from its end, when its doses end it. */
        val stepProgress: String? = null,
        /** The amount of the step in force, `0.5 mg`. */
        val stepDose: String? = null,
        /** The program it belongs to, if any. */
        val programId: String? = null,
    )

    enum class Origin { Fixture, Live }

    /**
     * Today's own Core answer for the day (`TodaySnapshot` / `goose.todayCore`): the caffeine still on board at
     * [bedtimeEpochSec], and each compound's day stream over `[windowStartEpochSec, windowEndEpochSec)`.
     */
    data class DayCore(
        val caffeineAtBedtimeMg: Double,
        val bedtimeEpochSec: Long,
        val windowStartEpochSec: Long,
        val windowEndEpochSec: Long,
        val channels: List<DayChannel>,
    )

    /**
     * One compound's day stream: its level in its own display unit, one sample per step of the day window. [shares]
     * are the same samples as shares of the compound's peak, as the core sends them; [slot] is its colour place.
     */
    data class DayChannel(
        val compoundId: String, val rawCanonicalSamples: List<Float>, val slot: Int = 0, val shares: List<Float> = emptyList(),
    )

    /** Pre-truncation channel membership from Core v4 (`TodaySnapshotV4.membership`). */
    data class ChannelMembership(
        val eligibleDrawableIds: List<String>,
        val onBoardIds: List<String>,
        val sampledChannelIds: List<String>,
        val omittedChannelIds: List<String>,
        val ringedIds: List<String>,
        val intakeOnlyIds: List<String>,
        val headlineSummary: String,
    ) {
        /** Exact pre-truncation readout, e.g. `15 on board · 2 ringed · 12 sampled · 3 omitted`. */
        val summaryLine: String
            get() = "${onBoardIds.size} on board · ${ringedIds.size} ringed · ${sampledChannelIds.size} sampled · ${omittedChannelIds.size} omitted"
    }

    /** The one input every projection reads. A fixture fills all of it; live fills what Android's Core bridge carries. */
    data class JournalSource(
        val origin: Origin,
        val nowEpochSec: Long,
        val zone: ZoneId,
        val bedtimeEpochSec: Long?,
        val onBoard: List<OnBoardLevel>,
        val overlay: OverlayCurves?,
        val due: List<DueStack>,
        val doses: List<LoggedDose>,
        val lots: List<Lot>,
        val programs: List<ProgramSummaryDto>,
        val rollups: List<ProgramRollupDto>,
        val schedules: List<ScheduleFacts>,
        /** Core's adherence calendar; null where Android's bridge does not carry it yet (live). */
        val adherence: AdherenceSummaryDto?,
        /** Today's Core answer for the day; null where Today has none (Sample Mode, no native core). */
        val dayCore: DayCore? = null,
        /** Pre-truncation v4 channel membership (`15 on board · 2 ringed · 12 sampled · 3 omitted`). */
        val membership: ChannelMembership? = null,
        /** Core v4 site rotation rings keyed by compound. */
        val siteRings: List<SiteRotationRingDto> = emptyList(),
        /** Core v4 vial bench lot cards (active + expired/refusal). */
        val vialBenchLots: List<VialBenchLotCardDto> = emptyList(),
        /** The instant [onBoard] was read at when it is not now: the bedtime of a past day. */
        val levelAtEpochSec: Long? = null,
        /** Under 1% of a dose: named in one line under the rows (the core's `almostGoneIds`). */
        val almostGoneIds: List<String> = emptyList(),
        /** Logged on the day and nobody can give a level (the core's `withoutLevelIds`). */
        val withoutLevelIds: List<String> = emptyList(),
        /** The unit the user reads a body's weight in. The core's own are kilograms. */
        val massSystem: UnitSystem = UnitSystem.METRIC,
    ) {
        /** The instant every level on the page is for. */
        val levelsAt: Long get() = levelAtEpochSec ?: nowEpochSec
        val today: LocalDate get() = JournalFormat.bioDay(nowEpochSec, zone)
    }

    // ------------------------------------------------------------------ names, routes, signals

    fun canonical(id: String): String =
        ClinicalCatalog.findByIdOrAlias(id)?.id ?: id.trim().lowercase(Locale.US)

    /** `Tirzepatide`, `Melatonin ER`: the short name the deck and the due rows print. */
    fun shortName(id: String): String {
        val key = canonical(id)
        return when (key) {
            "bpc_157", "bpc157" -> "BPC-157"
            "tb_500", "tb500" -> "TB-500"
            "alpha_gpc" -> "Alpha-GPC"
            "l_tyrosine" -> "L-Tyrosine"
            "l_theanine" -> "L-Theanine"
            "semaglutide_oral" -> "Sema oral"
            "ashwagandha" -> "Ashwagandha"
            ClinicalCatalog.SEMAGLUTIDE_SC.id -> "Semaglutide SC"
            ClinicalCatalog.TIRZEPATIDE_SC.id -> "Tirzepatide"
            ClinicalCatalog.MELATONIN_IR.id -> "Melatonin IR"
            ClinicalCatalog.MELATONIN_ER.id -> "Melatonin ER"
            ClinicalCatalog.MAGNESIUM_GLYCINATE.id -> "Mg Glycinate"
            ClinicalCatalog.ETHANOL.id -> "Alcohol"
            else -> ClinicalCatalog.findByIdOrAlias(key)?.name?.substringBefore(" (")?.trim()
                ?: key.split('_').joinToString(" ") { part -> part.replaceFirstChar { it.titlecase(Locale.US) } }
        }
    }

    /** The lane a compound joins once the hero holds more compounds than it can give a lane each. */
    enum class Family(val title: String) { Injectable("Injectable"), Oral("Oral & buccal"), Other("Nasal, skin & other") }

    data class RouteBadge(val route: Route?, val extendedRelease: Boolean?) {
        val routeShort: String
            get() = when (route) {
                Route.ORAL -> "Oral"
                Route.SUBCUTANEOUS -> "SC"
                Route.INTRAMUSCULAR -> "IM"
                Route.BUCCAL -> "Buccal"
                Route.SUBLINGUAL -> "SL"
                Route.IV_BOLUS -> "IV"
                Route.INSUFFLATED -> "Nasal"
                Route.INHALED -> "Inhaled"
                Route.RECTAL -> "Rectal"
                Route.TRANSDERMAL -> "Patch"
                null -> "Route not logged"
            }
        val text: String get() = listOfNotNull(routeShort, extendedRelease?.let { if (it) "ER" else "IR" }).joinToString(" · ")
        val family: Family
            get() = when {
                route?.takesSite == true -> Family.Injectable
                route == Route.ORAL || route == Route.SUBLINGUAL || route == Route.BUCCAL -> Family.Oral
                else -> Family.Other
            }
    }

    /** The route the wearer last took [compoundId] by, else what the due row plans, else the catalogue default. */
    fun routeBadge(compoundId: String, src: JournalSource): RouteBadge {
        val id = canonical(compoundId)
        val logged = src.doses.filter { canonical(it.compoundId) == id && it.route != null }.maxByOrNull { it.takenAtEpochSec }
        val planned = src.due.flatMap { it.items }.firstOrNull { canonical(it.compoundId) == id && it.route != null }
        val spec = ClinicalCatalog.findByIdOrAlias(id)
        val route = logged?.route ?: planned?.route ?: spec?.defaultRoute
        val er = spec?.defaultFormulation?.name?.let { it == "EXTENDED_BIMODAL" }
        return RouteBadge(route, er)
    }

    /** The place of every compound the Now page lists that has one: on board, the hero's curves, due today. */
    fun compoundSlots(src: JournalSource): Map<String, Int> = GooseCompoundColors.distinctSlots(
        src.onBoard.map { canonical(it.compoundId) } + src.overlay?.curves.orEmpty().map { canonical(it.compoundId) } +
            src.due.flatMap { g -> g.items.map { canonical(it.compoundId) } },
    )

    fun slotFor(compoundId: String, slots: Map<String, Int>): Int? = slots[GooseCompoundColors.canonicalKey(canonical(compoundId))]

    fun siteLabel(site: InjectionSiteCode): String = when (site) {
        InjectionSiteCode.ABDOMEN_UL -> "Abdomen UL"
        InjectionSiteCode.ABDOMEN_UR -> "Abdomen UR"
        InjectionSiteCode.ABDOMEN_LR -> "Abdomen LR"
        InjectionSiteCode.ABDOMEN_LL -> "Abdomen LL"
        InjectionSiteCode.LEFT_DELT -> "Left delt"
        InjectionSiteCode.RIGHT_DELT -> "Right delt"
        InjectionSiteCode.LEFT_QUAD -> "Left quad"
        InjectionSiteCode.RIGHT_QUAD -> "Right quad"
        InjectionSiteCode.LEFT_GLUTE -> "Left glute"
        InjectionSiteCode.RIGHT_GLUTE -> "Right glute"
        InjectionSiteCode.VENTROGLUTE_L -> "Ventroglute L"
        InjectionSiteCode.VENTROGLUTE_R -> "Ventroglute R"
        InjectionSiteCode.SUBLINGUAL -> "Sublingual"
        InjectionSiteCode.ORAL -> "Oral"
    }

    // ------------------------------------------------------------------ exposure deck (Now)

    /** One compound on the `Now` deck. */
    data class ExposureLine(
        val id: String,
        val name: String,
        /**
         * `83 mg est.`: the level with its unit, which can change with the number, so the two are never kept apart. Null for
         * a compound due today with no kinetic curve.
         */
        val level: GooseReadout?,
        /** What the meter shows: the level on board; null when nothing is left (it draws no meter) or it has no curve. */
        val meterValue: Double?,
        val meterPeak: Double?,
        val badge: RouteBadge,
        val halfLifeText: String?,
        val lastDoseEpochSec: Long?,
        /** `Last 08:00`, in the source's zone. */
        val lastDoseText: String?,
        /** `Due 21:00` or `Below threshold 23:12`. */
        val next: String?,
        /**
         * The share the meter shows when the day stream has one: the level now over the compound's own peak in the
         * day window (`TodayDialLogic.onBoardShare`, the share Today's on-board count reads). Null falls back to
         * [meterValue] over [meterPeak].
         */
        val meterShare: Double? = null,
        /** The core says it is on board: the deck's heading counts these lines. */
        val onBoard: Boolean = false,
        /** What stands where the amount would when [level] is null. */
        val noAmountText: String = "No curve",
        /** [OnBoardLevel.leftOutText], printed under the level. */
        val leftOutText: String? = null,
    ) {
        /**
         * [level]'s number and [level]'s unit, for a caller that takes the two. Neither goes with any other: 0.0042 mg has
         * the number `4.2` and the unit `µg est.`
         */
        val amountText: String? get() = level?.parts?.first()?.number
        val unit: String get() = level?.parts?.first()?.unit.orEmpty()

        /** LEDs lit, exactly as `GooseMeter` lights them. */
        val litLeds: Int get() = meterShare?.let { litLeds(it, 1.0) } ?: litLeds(meterValue, meterPeak)

        /**
         * A modelled compound with nothing left: one line (dot, name, route, last dose, amount) and no meter, since a
         * meter of unlit cells says nothing the `0` beside it has not.
         */
        val isCompact: Boolean get() = level != null && meterValue == null

        val spoken: String
            get() = listOfNotNull(name, level?.let { "${it.spoken} on board" } ?: noAmountText.lowercase(Locale.US), leftOutText, badge.text, next)
                .joinToString(", ")
    }

    const val METER_PIPS = 32

    /**
     * `GooseMeter`'s own LED rule, the same on both phones (iOS `GooseMeter.litCount`): none at zero,
     * `max(1, round(pips × normalize(value, 0…peak)))` for any level above zero, so a level the row prints is never
     * shown on a dark meter.
     */
    fun litLeds(value: Double?, peak: Double?, pips: Int = METER_PIPS): Int {
        if (value == null || peak == null || !peak.isFinite() || peak <= 0) return 0
        val fraction = normalize(value, 0.0..peak) ?: return 0
        if (!(fraction > 0.0)) return 0
        return (pips * fraction).roundToInt().coerceIn(1, pips)
    }

    /**
     * The one denominator for every `% of peak` on Doses, and for a deck meter with no day stream (a meter with one
     * reads the day share, `ExposureLine.meterShare`): each compound's highest modelled level, in its
     * display unit, across what the page draws: its track's own peak (the river window), the overlay's peak, and
     * today's day stream (`TodaySnapshot.channels`, 512 samples a day). Every source is a level in the compound's
     * display unit, so the highest compares like with like. Keyed by canonical id; a compound with no positive level
     * has no entry.
     */
    fun peaks(src: JournalSource): Map<String, Double> {
        val best = HashMap<String, Double>()
        fun offer(id: String, value: Double?) {
            if (value == null || !value.isFinite() || value <= 0.0) return
            val key = canonical(id)
            best[key] = maxOf(best[key] ?: 0.0, value)
        }
        src.onBoard.forEach { offer(it.compoundId, it.peakCanonical) }
        src.overlay?.curves?.forEach { offer(it.compoundId, it.peakCanonical) }
        src.dayCore?.channels?.forEach { c -> offer(c.compoundId, c.rawCanonicalSamples.filter { it.isFinite() }.maxOrNull()?.toDouble()) }
        return best
    }

    /** `true` when [text] prints as zero (`"0"`, `"0.0"`). To ask whether anything is left, test the number itself. */
    fun printsZero(text: String): Boolean = text.isNotEmpty() && text.all { it == '0' || it == '.' || it == ',' }

    /**
     * Every compound on board, plus every compound due today that has no curve, largest share of its own peak first.
     * Never clipped: the twelve-compound fixture draws twelve lines.
     */
    /** Each day stream's level now over its own day peak, for the meter of a row and nothing else. */
    private fun meterShares(src: JournalSource): Map<String, Double?> = src.dayCore?.let { core ->
        core.channels.associate { c ->
            val raw = DoubleArray(c.rawCanonicalSamples.size) { c.rawCanonicalSamples[it].toDouble() }
            val epochs = TodayDialSources.sampleEpochs(core.windowStartEpochSec, core.windowEndEpochSec - core.windowStartEpochSec, raw.size)
            canonical(c.compoundId) to TodayDialLogic.onBoardShare(raw, epochs, src.levelsAt * 1_000L)
        }
    }.orEmpty()

    /** The compounds the core says are on board: every door that says how many, or which, asks here. */
    fun onBoardIds(src: JournalSource): List<String> =
        src.membership?.onBoardIds?.map(::canonical) ?: src.onBoard.map { canonical(it.compoundId) }.distinct()

    /**
     * A level now, as the one formatter writes it. The core solves in mg, mL or IU; the level starts in the unit the
     * compound is dosed in, so BPC-157 reads `250 µg est.` and not `0.25 mg est.` The catalogue names that unit, or the last
     * dose does for a compound of the user's own. Alcohol is a concentration and stays in g/dL, and a compound with only
     * phases has a share of its strongest one, which is no amount.
     */
    private fun levelReadout(o: OnBoardLevel, src: JournalSource): GooseReadout {
        if (o.unitLabel == "g/dL") return GooseFormatter.bloodAlcohol(o.activeNowCanonical)
        if (o.unitLabel.startsWith("%")) return GooseFormatter.percent(o.activeNowCanonical)
        val id = canonical(o.compoundId)
        // A level in a unit nobody knows is no number.
        val solved = DoseUnit.fromCode(o.unitLabel) ?: return GooseReadout(listOf(GooseReadoutPart(GooseFormatter.noValue)))
        val dosed = ClinicalCatalog.findByIdOrAlias(id)?.defaultDose?.unit
            ?: src.doses.filter { canonical(it.compoundId) == id && it.takenAtEpochSec <= src.levelsAt }
                .maxByOrNull { it.takenAtEpochSec }?.let { DoseUnit.fromCode(it.unit) }
        val unit = dosed?.takeIf { it.family == solved.family } ?: solved
        return GooseFormatter.level(o.activeNowCanonical * solved.toCanonicalFactor / unit.toCanonicalFactor, unit)
    }

    fun exposureLines(src: JournalSource): List<ExposureLine> {
        // What is due is due now. It says nothing about a past day.
        val dueAt = src.due.takeIf { src.levelAtEpochSec == null }.orEmpty().flatMap { group -> group.items.map { canonical(it.compoundId) to group } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, groups) -> groups.minByOrNull { it.dueAtEpochSec ?: Long.MAX_VALUE }!! }
        fun last(id: String): LoggedDose? =
            src.doses.filter { canonical(it.compoundId) == id && it.takenAtEpochSec <= src.levelsAt }.maxByOrNull { it.takenAtEpochSec }
        fun lastDose(id: String): Long? = last(id)?.takenAtEpochSec
        fun next(id: String, clear: Long?): String? {
            // The due row's own fields: `Due 09:00`, `Overdue 09:00` or `Next in 5 days`, never a word twice.
            dueAt[id]?.let { g -> return dueParts(g, src).line }
            if (clear != null && clear > src.levelsAt) return "Below threshold ${JournalFormat.clock(clear, src.zone)}"
            return null
        }
        val onePeak = peaks(src)
        fun share(o: OnBoardLevel): Double = onePeak[canonical(o.compoundId)]?.let { o.activeNowCanonical / it } ?: 0.0
        val dayShare = meterShares(src)
        val lines = src.onBoard
            .sortedWith(compareByDescending<OnBoardLevel> { share(it) }.thenBy { canonical(it.compoundId) })
            .map { o ->
                val id = canonical(o.compoundId)
                val isLeft = o.activeNowCanonical.isFinite() && o.activeNowCanonical > 0.0
                val lineShare = if (dayShare.isNotEmpty()) {
                    dayShare[id]
                } else {
                    onePeak[id]?.let { o.activeNowCanonical / it } ?: if (isLeft) 1.0 else null
                }
                ExposureLine(
                    id = id, name = shortName(id), level = levelReadout(o, src),
                    meterValue = if (isLeft) o.activeNowCanonical else null,
                    meterPeak = onePeak[id], badge = routeBadge(id, src),
                    halfLifeText = o.halfLifeHours?.let { "Half-life ${JournalFormat.hours(it)}" },
                    lastDoseEpochSec = lastDose(id), lastDoseText = last(id)?.let { "Last ${JournalFormat.doseClock(it, src.zone)}" },
                    next = next(id, o.clearBelowEpochSec),
                    meterShare = lineShare?.takeIf { it > 0.0 && isLeft },
                    onBoard = true,
                    leftOutText = o.leftOutText,
                )
            }.toMutableList()
        val present = lines.map { it.id }.toMutableSet()
        for (id in src.withoutLevelIds.map(::canonical)) {
            if (!present.add(id)) continue
            lines += ExposureLine(
                id = id, name = shortName(id), level = null, meterValue = null, meterPeak = null,
                badge = routeBadge(id, src), halfLifeText = null, lastDoseEpochSec = lastDose(id),
                lastDoseText = last(id)?.let { "Last ${JournalFormat.doseClock(it, src.zone)}" },
                next = listOfNotNull(next(id, null), GooseFormatter.noLevel).joinToString(" · "),
                noAmountText = if (last(id)?.unrecorded == true) GooseFormatter.amountNotRecorded else "No level",
            )
        }
        dueAt.entries.sortedWith(compareBy({ it.value.dueAtEpochSec ?: Long.MAX_VALUE }, { it.key })).forEach { (id, _) ->
            if (present.add(id)) {
                lines += ExposureLine(
                    id = id, name = shortName(id), level = null, meterValue = null, meterPeak = null,
                    badge = routeBadge(id, src), halfLifeText = null, lastDoseEpochSec = lastDose(id),
                    lastDoseText = last(id)?.let { "Last ${JournalFormat.doseClock(it, src.zone)}" },
                    next = next(id, null),
                )
            }
        }
        return lines
    }

    // ------------------------------------------------------------------ composite hero (Now)

    /**
     * The `Now` hero: every compound's level as a share of its own peak, one lane per compound up to three, then one lane
     * per route family holding every compound of that family. No compound is dropped whatever the count; a compound whose
     * curve is flat zero over the whole window draws no flat line (the deck still lists it). An empty overlay is no plot.
     */
    fun exposureHero(
        src: JournalSource,
        tokens: GooseTokens? = null,
        focusedCompoundId: String? = null,
    ): CompositePlotSpec? {
        val overlay = src.overlay ?: return null
        val clock = overlay.curves.flatMap { it.epochsSec }
        if (clock.size < 2) return null
        val end = minOf(clock.max(), src.nowEpochSec + 86_400L)
        val start = maxOf(clock.min(), end - 8 * 86_400L)
        if (end <= start) return null
        val domain = (start * 1_000L)..(end * 1_000L)
        val onePeak = peaks(src)
        // The overlay's percent of its own peak, back to a level, then over the page's one peak ([peaks]).
        fun scale(curve: OverlayCurves.Curve): Double =
            curve.peakCanonical?.let { own -> onePeak[canonical(curve.compoundId)]?.let { own / it } } ?: 1.0
        fun samples(curve: OverlayCurves.Curve): List<PlotSpec.Sample> {
            val k = scale(curve)
            return curve.epochsSec.zip(curve.percentOfPeak)
                .filter { (t, _) -> t in start..end }
                .map { (t, v) -> PlotSpec.Sample(t * 1_000L, v.takeIf { it.isFinite() }?.let { it * k }, canonical(curve.compoundId), "%") }
        }
        // Every curve with a level above zero in the window is drawn, as the iPhone draws every overlay lane: a floor of
        // 0.05 % hid fixture 01's sublingual melatonin (0.025 % of the page's peak), a measurement on the deck and
        // nowhere on the plot. Only a curve that is flat zero draws no line.
        val drawn = overlay.curves.filter { curve -> samples(curve).any { (it.value ?: 0.0) > 0.0 } }
        if (drawn.isEmpty()) return null
        val groups: List<Triple<String, String, List<OverlayCurves.Curve>>> = if (drawn.size <= 3) {
            drawn.map { Triple(canonical(it.compoundId), shortName(it.compoundId), listOf(it)) }
        } else {
            val byFamily = drawn.groupBy { routeBadge(it.compoundId, src).family }
            Family.entries.mapNotNull { family ->
                byFamily[family]?.takeIf { it.isNotEmpty() }?.let { Triple("family.${family.name}", "${family.title} · ${it.size}", it) }
            }
        }
        val slots = compoundSlots(src)
        fun hue(compoundId: String): Color? = tokens?.let { GooseCompoundColors.forCompound(canonical(compoundId), it) }
        val lanes = groups.map { (id, title, curves) ->
            CompositeLaneSpec(
                id = id, kind = CompositeLaneSpec.Kind.Line, label = title,
                series = curves.map {
                    val cid = canonical(it.compoundId)
                    CompositeLaneSpec.Series(
                        id = cid,
                        signal = Signal.Neutral,
                        samples = samples(it),
                        colorOverride = hue(it.compoundId),
                        seriesId = cid,
                        compoundSlot = slotFor(it.compoundId, slots),
                    )
                },
                unit = ROUTE_LANE_UNIT, values = 0.0..100.0, height = JournalFormat.laneHeight(curves.size),
            )
        }
        val markers = buildList {
            if (src.nowEpochSec * 1_000L in domain) add(PlotSpec.VerticalMarker(src.nowEpochSec * 1_000L, "Now", Signal.Neutral, pillAtTop = true))
            src.bedtimeEpochSec?.takeIf { it > src.nowEpochSec && it * 1_000L in domain }?.let {
                add(PlotSpec.VerticalMarker(it * 1_000L, "Bed", Signal.Sleep, pillAtTop = true))
            }
        }
        return CompositePlotSpec(
            id = "door2.now.hero", domain = domain, lanes = lanes,
            spoken = "${GooseFormatter.compounds(drawn.size)}, each as a share of its own peak",
            scale = if (end - start > 36 * 3_600L) RulerScale.Days21 else RulerScale.Hours36,
            markers = markers, zone = src.zone,
            focusedSeriesId = focusedCompoundId?.let(::canonical),
        )
    }

    /** Every series the hero draws, across all its lanes. */
    fun heroSeriesCount(spec: CompositePlotSpec?): Int = spec?.lanes?.sumOf { it.series.size } ?: 0

    // ------------------------------------------------------------------ load chart (Now)

    /**
     * The chart card's range switch (iOS `JournalPage.LoadRange`, `JournalModels.swift:300-312`). [id] is the segment's
     * id, the iPhone's accessibility identifier.
     */
    enum class LoadRange(val id: String) {
        Today("doses.span.today"),
        Week("doses.span.7d");

        /** A past page's day is not today: its 24 hours read `24 h`. */
        fun title(past: Boolean): String = when (this) {
            Today -> if (past) "24 h" else "Today"
            Week -> "7 d"
        }

        companion object {
            /** The range `Now` opens on. */
            val Initial = Today

            fun of(id: String): LoadRange? = entries.firstOrNull { it.id == id }
        }
    }

    /**
     * The range the card opens on before the wearer picks one: `7 d` when the day has no stream `Today` can draw (no
     * day core, or no channel of two samples or more, the rule [todayLoad] draws by) and the week composite exists;
     * otherwise [LoadRange.Initial]. So the card never opens empty while `7 d` has a plot (Sample Mode, a phone without
     * the native core). Read from the source before any chip filter, so a chip never flips the range. The iPhone
     * always opens on `Today` (`DosesScreen.swift:254`); its day core always carries streams.
     */
    fun initialRange(src: JournalSource): LoadRange {
        val noStream = src.dayCore?.channels.orEmpty().none { it.rawCanonicalSamples.size >= 2 }
        return if (noStream && exposureHero(src) != null) LoadRange.Week else LoadRange.Initial
    }

    /** How a load plot's lanes are cut: one compound each, in its own unit, or one route family each, in `% of peak`. */
    enum class LoadGrouping { PerCompound, ByRoute }

    /** A compound named at its peak: the lane it is in, and the instant and plotted value of its highest sample. */
    data class PeakMark(
        val lane: Int,
        val compoundId: String,
        val text: String,
        val peakEpochMs: Long,
        val peakValue: Double,
    )

    /** What the chart card draws for one range: the composite, how its lanes are cut, the names at peaks, its caption. */
    data class LoadPlot(val spec: CompositePlotSpec, val grouping: LoadGrouping, val peaks: List<PeakMark>, val caption: String)

    /** `Today` gives each compound its own lane, in its own unit, up to this many; past it, lanes by route. */
    const val TODAY_COMPOUND_LANE_LIMIT = 4

    /** A route lane's unit: each line a share of its compound's one peak ([peaks]). */
    const val ROUTE_LANE_UNIT = "% of peak"

    /** Lines named at their peak. */
    const val LABELLED_LINE_LIMIT = 4

    /**
     * The words a load lane prints in its caption strip: its title and its unit, joined as the iPhone joins them
     * (`GooseCartesianPlotCaption.text`, `GooseCartesianPlot.swift:113-121`: `[title, unit]` with `" · "`). A blank
     * unit is left out, never printed as a dangling separator.
     */
    fun laneCaption(title: String, unit: String): String = listOf(title, unit).filter { it.isNotBlank() }.joinToString(" · ")

    /**
     * A compound's display unit: what its on-board level prints in (the Core's `displayUnitLabel`), else the unit the
     * catalogue's model solves in ([levelUnitLabel]). [DayChannel] carries no unit of its own.
     */
    fun displayUnit(compoundId: String, src: JournalSource): String {
        val id = canonical(compoundId)
        src.onBoard.firstOrNull { canonical(it.compoundId) == id }?.unitLabel?.takeIf { it.isNotBlank() }?.let { return it }
        return ClinicalCatalog.findByIdOrAlias(id)?.levelUnitLabel().orEmpty()
    }

    /**
     * A lane's value range, the iPhone's rule (`CorePlotTrace.yBounds`, `GooseCartesianPlotLayout.swift:124-157`): the
     * lowest to the highest finite value of every series; a flat lane (every value equal, every sample 0 included) is
     * padded by `max(1, |value| × 2 %)` each way. Null when the lane has no finite value.
     */
    fun laneRange(series: List<List<PlotSpec.Sample>>): ClosedFloatingPointRange<Double>? {
        var low = Double.POSITIVE_INFINITY
        var high = Double.NEGATIVE_INFINITY
        for (samples in series) for (sample in samples) {
            val v = sample.value?.takeIf { it.isFinite() } ?: continue
            low = minOf(low, v)
            high = maxOf(high, v)
        }
        if (!low.isFinite() || !high.isFinite() || !(high - low).isFinite()) return null
        if (high == low) {
            val pad = maxOf(1.0, kotlin.math.abs(high) * 0.02)
            return (low - pad)..(high + pad)
        }
        return low..high
    }

    /**
     * Only [compoundIds] (the card's compound chips), in the day streams and the overlay; every compound when none is
     * chosen. A chosen compound with no day stream leaves `Today` none, so `Today` says it has no curve rather than
     * drawing compounds the chip left out. The overlay keeps every compound when none of the chosen has a curve there.
     */
    fun focus(src: JournalSource, compoundIds: Set<String>): JournalSource {
        if (compoundIds.isEmpty()) return src
        val keep = compoundIds.map(::canonical).toSet()
        val curves = src.overlay?.curves?.filter { canonical(it.compoundId) in keep }
        return src.copy(
            dayCore = src.dayCore?.let { core -> core.copy(channels = core.channels.filter { canonical(it.compoundId) in keep }) },
            overlay = src.overlay?.let { overlay -> if (curves.isNullOrEmpty()) overlay else overlay.copy(curves = curves) },
        )
    }

    /**
     * `Today`: the biological day (`04:00` to `04:00`) of [JournalSource.dayCore], from Today's own day streams
     * ([DayCore.channels]), the iPhone's `todayLoad` (`JournalModels.swift:348-430`). Up to [TODAY_COMPOUND_LANE_LIMIT]
     * compounds draw one lane each in their own unit, captioned in the compound's ink lifted to read on [captionGrounds]
     * (the grounds of the card the caption sits in); more draw one lane per route [Family], each line a share of its one
     * peak ([peaks]), with the [LABELLED_LINE_LIMIT] largest by their level now named at their peak. One `Now` (none on
     * a past day) and one `Bed` marker for the whole plot, on the rail. Bed is the day core's bedtime, the clock the
     * headline prints. Null when the day has no stream: nothing else stands in for it.
     */
    fun todayLoad(
        src: JournalSource,
        tokens: GooseTokens? = null,
        captionGrounds: List<Color> = emptyList(),
        focusedCompoundId: String? = null,
    ): LoadPlot? {
        val core = src.dayCore ?: return null
        val start = core.windowStartEpochSec
        val end = maxOf(core.windowEndEpochSec, start + 1)
        // A stream of fewer than two samples draws no line (`JournalModels.swift:357-360`).
        val channels = core.channels.filter { it.rawCanonicalSamples.size >= 2 }
        if (channels.isEmpty()) return null
        val domain = (start * 1_000L)..(end * 1_000L)
        val onePeak = peaks(src)
        val slots = compoundSlots(src)
        fun hue(id: String): Color? = tokens?.let { GooseCompoundColors.forCompound(id, it) }
        // `JournalModels.swift:364-375`: raw levels in the compound's unit, or a share of its one peak; a sample that is
        // not finite is a hole, never a zero. The samples sit on the Core's own grid across the window.
        fun samples(channel: DayChannel, percent: Boolean): List<PlotSpec.Sample> {
            val id = canonical(channel.compoundId)
            val peak = onePeak[id] ?: 0.0
            val unit = if (percent) "%" else displayUnit(id, src)
            val epochs = TodayDialSources.sampleEpochs(start, end - start, channel.rawCanonicalSamples.size)
            return channel.rawCanonicalSamples.mapIndexed { i, raw ->
                val v = raw.toDouble()
                val value = if (percent) (if (peak > 0) v / peak * 100 else 0.0) else v
                PlotSpec.Sample(epochs[i] * 1_000L, value.takeIf { it.isFinite() }, id, unit)
            }
        }
        fun series(channel: DayChannel, percent: Boolean) = canonical(channel.compoundId).let { id ->
            CompositeLaneSpec.Series(
                id = id,
                signal = Signal.Neutral,
                samples = samples(channel, percent),
                colorOverride = hue(id),
                seriesId = id,
                compoundSlot = slotFor(id, slots),
            )
        }
        val grouping = if (channels.size <= TODAY_COMPOUND_LANE_LIMIT) LoadGrouping.PerCompound else LoadGrouping.ByRoute
        val lanes = if (grouping == LoadGrouping.PerCompound) {
            channels.map { channel ->
                val id = canonical(channel.compoundId)
                val drawn = series(channel, percent = false)
                val unit = displayUnit(id, src)
                CompositeLaneSpec(
                    id = id, kind = CompositeLaneSpec.Kind.Line, label = shortName(id), series = listOf(drawn),
                    unit = unit, values = laneRange(listOf(drawn.samples)) ?: 0.0..1.0,
                    height = JournalFormat.laneHeight(1),
                    // `Caffeine · mg`: the iPhone's `title · unit` (`JournalModels.swift:387`, `GooseCartesianPlot.swift:39`).
                    caption = laneCaption(shortName(id), unit),
                    // The lane names its compound in the compound's ink, lifted as far as small text needs on the card.
                    captionColor = hue(id)?.let { LegibleInk.ink(it, captionGrounds) },
                    // The plot's own callout and TalkBack reading print the level as the header does: by the one level
                    // rule, at the needle's instant (`0.016`, never the old one decimal at the nearer sample, `0.0`).
                    valueFormat = GooseLevelFormat.reading,
                    scrubReading = CompositeLaneSpec.ScrubReading.Linear,
                )
            }
        } else {
            // `JournalModels.swift:396-407`: families in their declared order, each holding its members in stream order.
            val byFamily = channels.groupBy { routeBadge(it.compoundId, src).family }
            Family.entries.mapNotNull { family ->
                val members = byFamily[family]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val drawn = members.map { series(it, percent = true) }
                val title = "${family.title} · ${members.size}"
                CompositeLaneSpec(
                    id = "family.${family.name}", kind = CompositeLaneSpec.Kind.Line, label = title,
                    series = drawn, unit = ROUTE_LANE_UNIT, values = laneRange(drawn.map { it.samples }) ?: 0.0..1.0,
                    height = JournalFormat.laneHeight(members.size),
                    // `Oral & buccal · 5 · % of peak` (`JournalModels.swift:405`, `GooseCartesianPlot.swift:39`).
                    caption = laneCaption(title, ROUTE_LANE_UNIT),
                    // Each line's share at the needle's instant, in the iPhone's plot number (`62.46 %`), every
                    // series of the lane as the iPhone's readout reads it (round 8: one route reading on both phones).
                    scrubReading = CompositeLaneSpec.ScrubReading.Linear,
                    valueFormat = GooseLevelFormat.plotReading,
                    readsEverySeries = true,
                )
            }
        }
        // A past page's day ended before now: it is "this day", never "today" (`JournalModels.swift:410-411`).
        val dayWord = if (src.nowEpochSec >= end) "this day" else "today"
        val markers = buildList {
            if (src.nowEpochSec * 1_000L in domain) add(PlotSpec.VerticalMarker(src.nowEpochSec * 1_000L, "Now", Signal.Neutral, pillAtTop = true))
            if (core.bedtimeEpochSec * 1_000L in domain) add(PlotSpec.VerticalMarker(core.bedtimeEpochSec * 1_000L, "Bed", Signal.Sleep, pillAtTop = true))
        }
        val spec = CompositePlotSpec(
            id = "doses.today", domain = domain, lanes = lanes,
            spoken = if (grouping == LoadGrouping.PerCompound) "${GooseFormatter.compounds(channels.size)} $dayWord, each in its own unit"
            else "${GooseFormatter.compounds(channels.size)} $dayWord, by route, each as a share of its own peak",
            scale = RulerScale.Hours36, markers = markers, zone = src.zone, axisFormat = PlotSpec.AxisFormat.Clock24h,
            // The callout (which the header prints too) joins its clauses with Today's separator, and lists only the
            // levels that print above zero, as the iPhone's chart reading does.
            readoutSeparator = TodayDialLogic.SEPARATOR,
            omitsZeroReadings = true,
            // A unit never leaves its number, nor a level its compound, as on Today's lines.
            keepsClausesWhole = true,
            // Fixed 24-hour HH:mm instrument clock matching Today and iPhone.
            readingClockFollowsPhone = false,
            focusedSeriesId = focusedCompoundId?.let(::canonical),
        )
        return LoadPlot(
            spec = spec,
            grouping = grouping,
            peaks = if (grouping == LoadGrouping.ByRoute) peakMarks(spec, src.nowEpochSec) else emptyList(),
            caption = if (grouping == LoadGrouping.PerCompound) "Active load" else "Active load · % peak",
        )
    }

    /**
     * `7 d`: the composite the card drew as `Curves` ([exposureHero], unchanged), with the [LABELLED_LINE_LIMIT]
     * largest lines named at their peak at every compound count (`JournalModels.swift:432-440`). The 8-day view keeps
     * every compound. Its `Bed` is the day core's bedtime when there is a day core, the clock the headline and `Today`
     * mark, so one page never shows two bedtimes; without one, the page's own.
     */
    fun weekLoad(
        src: JournalSource,
        tokens: GooseTokens? = null,
        focusedCompoundId: String? = null,
    ): LoadPlot? {
        // The plot's own callout reads as the header does: Today's separator, and only what prints above zero.
        val spec = exposureHero(src.dayCore?.let { src.copy(bedtimeEpochSec = it.bedtimeEpochSec) } ?: src, tokens, focusedCompoundId)
            ?.let { hero ->
                hero.copy(
                    // `7 d`'s lanes are shares: each series read at the instant in the iPhone's plot number and its
                    // sample's `%`, every series of a lane, as the iPhone's `7 d` reading prints them.
                    lanes = hero.lanes.map {
                        it.copy(scrubReading = CompositeLaneSpec.ScrubReading.Linear, valueFormat = GooseLevelFormat.plotReading, readsEverySeries = true)
                    },
                    readoutSeparator = TodayDialLogic.SEPARATOR, omitsZeroReadings = true, keepsClausesWhole = true,
                    readingClockFollowsPhone = false,
                )
            } ?: return null
        return LoadPlot(
            spec = spec,
            grouping = if (spec.lanes.any { it.id.startsWith("family.") }) LoadGrouping.ByRoute else LoadGrouping.PerCompound,
            peaks = peakMarks(spec, src.nowEpochSec),
            caption = "7d · % peak",
        )
    }

    /**
     * The [LABELLED_LINE_LIMIT] lines of [spec] with the highest plotted level at [nowEpochSec] (clamped into the
     * domain, so the end of a past day), each named at its highest sample inside the domain; the iPhone's `peakMarks`
     * (`JournalModels.swift:445-467`). Ties fall to the higher peak, then the id. A line that never rises above zero is
     * not named. Callers pass plots whose lines share one scale (`% of peak`), so the levels compare.
     */
    fun peakMarks(spec: CompositePlotSpec, nowEpochSec: Long): List<PeakMark> {
        val reference = (nowEpochSec * 1_000L).coerceIn(spec.domain.first, spec.domain.last)
        class Line(val lane: Int, val id: String, val level: Double, val peak: PlotSpec.Sample)
        val lines = ArrayList<Line>()
        spec.lanes.forEachIndexed { laneIndex, lane ->
            for (series in lane.series) {
                val inside = series.samples.filter { it.epochMs in spec.domain && it.value?.isFinite() == true }.sortedBy { it.epochMs }
                val id = inside.firstOrNull()?.source ?: continue
                val peak = inside.maxByOrNull { it.value ?: 0.0 } ?: continue
                if ((peak.value ?: 0.0) <= 0.0) continue
                val level = inside.lastOrNull { it.epochMs <= reference }?.value ?: inside.first().value ?: 0.0
                lines += Line(laneIndex, id, level, peak)
            }
        }
        return lines
            .sortedWith(compareByDescending<Line> { it.level }.thenByDescending { it.peak.value ?: 0.0 }.thenBy { it.id })
            .take(LABELLED_LINE_LIMIT)
            .map { PeakMark(it.lane, it.id, shortName(it.id), it.peak.epochMs, it.peak.value ?: 0.0) }
    }

    // ------------------------------------------------------------------ bed hero (Now)

    /**
     * The number that leads `Now`: the caffeine still on board at bed. It is the number Today's dial prints on its
     * on-board line (`TodayDialLogic.onBoardLine`: `Caffeine · 48 mg at bed`), read from the same Core field
     * (`TodaySnapshot.caffeine.atBedtimeMg`, solved at `TodaySnapshot.bedtimeEpochSec`) with the same floor and the
     * same rounding, so the two doors never disagree.
     */
    data class BedHero(val compoundName: String, val bedClock: String, val amount: String, val unit: String) {
        /** `Caffeine at bed · 23:00` */
        val caption: String get() = "$compoundName at bed · $bedClock"
        val spoken: String get() = "$compoundName at bed, $bedClock: $amount $unit, estimated"
    }

    /** Today prints the at-bed caffeine from half a milligram; below that it says nothing, and so does this. */
    const val BED_HERO_FLOOR_MG = TodayCaffeineAtBed.CAFFEINE_CARRYOVER_MIN_MG

    /** The `Now` hero, or null when there is no amount at bed. Never a zero hero. */
    fun bedHero(src: JournalSource): BedHero? {
        val core = src.dayCore ?: return null
        val mg = core.caffeineAtBedtimeMg
        if (!mg.isFinite() || mg < BED_HERO_FLOOR_MG) return null
        val amount = TodayDialLogic.atBedMilligrams(mg)
        return BedHero(shortName(ClinicalCatalog.CAFFEINE.id), JournalFormat.clock(core.bedtimeEpochSec, src.zone), amount, "mg")
    }

    // ------------------------------------------------------------------ due stack (Now)

    /**
     * Core's due groups as one-tap rows: names, amounts, the advisor's site and the vial Take draws from. [undo] carries the open 5 s (single) or 15 min (stack) window after a take.
     */
    fun dueRows(src: JournalSource, taken: Set<String> = emptySet(), undo: Map<String, DueStackRowSpec.Undo> = emptyMap()): List<DueStackRowSpec> =
        // Only what is due now is offered here. A dose days or hours away is on the deck with when it is next, and Log
        // dose is how it is taken early.
        src.due.filter { group ->
            group.id in taken || (dueParts(group, src).upcoming == null && group.phase != CoreBiohack.DueSlotPhase.COMING_UP)
        }.map { group ->
            val single = group.items.size == 1
            val first = group.items.firstOrNull()
            val parts = dueParts(group, src, taken = group.id in taken)
            val names = group.items.flatMap { item -> item.loggedByHand.map { it.doseId to shortName(item.compoundId) } }.toMap()
            val byHand = loggedByHandLine(group.items.flatMap { it.loggedByHand }, src.today, src.zone) { dose ->
                names[dose.doseId].takeIf { !single }
            }
            DueStackRowSpec(
                byHand = byHand.takeUnless { group.id in taken },
                id = group.id,
                title = if (single && first != null) shortName(first.compoundId) else group.items.joinToString(" + ") { shortName(it.compoundId) },
                dose = if (single && first != null) exactAmountText(first.amount) else "${group.items.size} doses",
                unit = if (single && first != null) first.unit else "",
                stackCount = group.items.size,
                site = group.items.firstNotNullOfOrNull { it.site }?.let(::siteLabel),
                draw = group.items.mapNotNull { it.vial }.joinToString(", ").ifBlank { null },
                due = parts.clock,
                taken = group.id in taken,
                undo = undo[group.id],
                upcoming = parts.upcoming,
                overdue = parts.overdue,
            )
        }

    /**
     * A due group's [clock] (`09:00`), whether it is [overdue], and a not-yet-due schedule's [upcoming] words
     * (`Next in 5 days`), kept apart so each is drawn in its own role and no word is printed twice.
     */
    data class DueParts(val clock: String?, val overdue: Boolean, val upcoming: String?) {
        /** The deck's meta-line words: `Due 09:00`, `Overdue 09:00` or `Next in 5 days`. */
        val line: String get() = upcoming ?: clock?.let { if (overdue) "Overdue $it" else "Due $it" } ?: "Due"
    }

    /**
     * Splits a due group once, for the due row and the deck's meta line alike. A slot gives its due instant, and the core
     * says when it is overdue. A schedule with no slot today gives only words (`Next in 5 days`), split off
     * here, never in the row. A [taken] group is not overdue.
     */
    fun dueParts(group: DueStack, src: JournalSource, taken: Boolean = false): DueParts {
        val at = group.dueAtEpochSec
        val label = group.dueLabel
        val upcoming = label?.takeIf { at == null && it.startsWith("Next ") }
        val clock = at?.let { JournalFormat.clock(it, src.zone) }
            ?: label?.takeIf { upcoming == null }?.removePrefix("Overdue ")?.removePrefix("Due ")
        val overdue = !taken && (group.phase?.let { it == CoreBiohack.DueSlotPhase.OVERDUE } ?: (label?.startsWith("Overdue ") == true))
        return DueParts(clock, overdue, upcoming)
    }

    /** The undo window a take opens: 5 s for one dose, 15 min for a stack (`IntakeCommit.undoWindowMs`). */
    fun undoWindowMs(stackCount: Int): Long = if (stackCount > 1) 15 * 60_000L else 5_000L

    // ------------------------------------------------------------------ programs

    fun kindOf(program: ProgramSummaryDto): ProgramCardSpec.Kind = when (program.kind) {
        ProgramKindCode.STACK -> if ((program.cycleOffDays ?: 0) > 0) ProgramCardSpec.Kind.OnOffCycle else ProgramCardSpec.Kind.DailyStack
        ProgramKindCode.TITRATION -> ProgramCardSpec.Kind.SteppedTitration
        ProgramKindCode.CYCLE -> ProgramCardSpec.Kind.OnOffCycle
        ProgramKindCode.NOF1_TRIAL -> ProgramCardSpec.Kind.NofOneTrial
    }

    fun cadence(intervalHours: Double): String = when {
        intervalHours == 24.0 -> "Daily"
        intervalHours == 168.0 -> "Weekly"
        intervalHours == 12.0 -> "Twice daily"
        intervalHours > 24.0 && intervalHours % 24.0 == 0.0 -> "Every ${(intervalHours / 24).toInt()} days"
        else -> "Every ${JournalFormat.number(intervalHours, 0)} h"
    }

    /** `5 on · 2 off`, the trial badge, or `Since Feb 15`: the program's own fields, no engine guess at today's phase. */
    fun programPhase(program: ProgramSummaryDto): String {
        val on = program.cycleOnDays
        val off = program.cycleOffDays
        return when {
            on != null && off != null && off > 0 -> "$on on · $off off"
            !program.trialStatusBadge.isNullOrBlank() -> program.trialStatusBadge
            else -> "Since ${JournalFormat.monthDay(LocalDate.parse(program.startDayIso))}"
        }
    }

    /**
     * One card per Core program (with its `ProgramResponseRollup` when the Core rolled one up), then one per schedule
     * outside any program. A titration's step, and how many of its doses are logged, are the core's
     * (`biohack.dueGroups` `scheduleStates`), never a calendar guess. Weight Δ is the card's `vs 14d Baseline`; an abstained rollup prints `Calibrating`.
     */
    fun programCards(src: JournalSource): List<ProgramCardSpec> {
        val programs = src.programs.filter { it.active }
        // Its label only when there are steps to tell apart, how many of its doses are logged, and how often.
        fun step(s: ScheduleFacts) = listOfNotNull(s.currentStepLabel?.takeIf { it.isNotBlank() && s.stepCount > 1 }, s.stepProgress, cadence(s.intervalHours))
        val cards = programs.map { program ->
            val rollup = src.rollups.firstOrNull { it.programId == program.id }
            val weight = rollup?.bodyWeightDelta?.takeUnless { it.isAbstained }?.deltaMean ?: rollup?.bodyWeightDeltaKg
            ProgramCardSpec(
                id = program.id, kind = kindOf(program), title = program.title, level = levelOf(program),
                // Too few doses have no share, and then both counts are said. The share of another span never stands in its place.
                phase = (listOfNotNull(programPhase(program).ifBlank { null }) + src.schedules.firstOrNull { it.programId == program.id }?.let(::step).orEmpty() + listOfNotNull(
                    program.adherence?.takeIf { it.tooFew && it.due > 0 }?.let { "${it.taken} of ${it.due} doses taken" },
                )).joinToString(" · "),
                adherencePercent = (rollup?.adherencePct ?: program.adherencePct)?.roundToInt(), nothingDueYet = program.adherence?.due == 0,
                baselineDelta = weight?.let { inUnit(it, src.massSystem) }, deltaUnit = if (weight != null) UnitFormatter.massUnit(src.massSystem) else "",
            )
        }
        // A program's own schedule is that program, and often has its id: it has no second card.
        val shown = programs.mapTo(HashSet()) { it.id }
        val scheduleCards = src.schedules.filter { it.programId == null || it.programId !in shown }.map { s ->
            val kind = if (s.stepCount > 1) ProgramCardSpec.Kind.SteppedTitration else ProgramCardSpec.Kind.DailyStack
            ProgramCardSpec(
                id = s.id, kind = kind, title = shortName(s.compoundId),
                phase = step(s).joinToString(" · "),
            )
        }
        return cards + scheduleCards
    }

    /** Peak or trough, by the Core's own peak/trough of today; null when it reported neither. */
    fun levelOf(program: ProgramSummaryDto): ProgramCardSpec.Level? {
        val peak = program.peakCanonical ?: return null
        val trough = program.troughCanonical ?: return null
        return if (peak > trough) ProgramCardSpec.Level.Peak else null
    }

    /** The rollup rows a Program Detail prints, each `Calibrating x/14` when the Core abstained. */
    data class RollupLine(val title: String, val value: String, val calibrating: Boolean, val kilograms: Double? = null) {
        /** A change of weight in the unit the user reads it in. Every other line has one unit. */
        fun shown(system: UnitSystem): String =
            if (kilograms == null) value else "${JournalFormat.signed(inUnit(kilograms, system))} ${UnitFormatter.massUnit(system)}"
    }

    private fun inUnit(kilograms: Double, system: UnitSystem): Double =
        if (system == UnitSystem.IMPERIAL) UnitFormatter.kgToPounds(kilograms) else kilograms

    fun rollupLines(rollup: ProgramRollupDto?): List<RollupLine> {
        if (rollup == null) return listOf(RollupLine("vs 14d Baseline", "Calibrating", true))
        fun line(title: String, delta: com.noop.data.MetricDeltaDto, unit: String): RollupLine =
            if (delta.isAbstained || delta.deltaMean == null) {
                RollupLine(title, "Calibrating ${delta.baselineSampleCount.coerceAtMost(14)}/14", true)
            } else {
                RollupLine(title, "${JournalFormat.signed(delta.deltaMean)} $unit".trim(), false)
            }
        return listOf(
            line("Weight", rollup.bodyWeightDelta, "kg").let { if (it.calibrating) it else it.copy(kilograms = rollup.bodyWeightDelta.deltaMean) },
            line("Resting HR", rollup.rhrDelta, "bpm"),
            line("HRV", rollup.hrvDelta, "ms"),
            line("Recovery", rollup.recoveryDelta, "%"),
            line("Deep sleep", rollup.deepDelta, "min"),
            line("REM", rollup.remDelta, "min"),
        )
    }

    // ------------------------------------------------------------------ adherence

    /**
     * The grid state of one Core day, by iOS `AdherenceGridSpec`'s decoding: a complete day with a titration step-up is
     * `StepUp`; `SKIPPED` is its own dash; `CLEAN_WASHOUT` reads as off. `UNSCHEDULED_EXTRA` and `INACTIVE` have no grid glyph
     * (null): nothing was due, so nothing is credited or missed.
     */
    fun gridState(day: AdherenceDayDto): GridState? {
        val coded = when (day.stateCode) {
            CoreAdherenceCode.COMPLETE -> GridState.Complete
            CoreAdherenceCode.PARTIAL -> GridState.Partial
            CoreAdherenceCode.MISSED -> GridState.Missed
            CoreAdherenceCode.SKIPPED -> GridState.Skipped
            CoreAdherenceCode.CYCLE_OFF, CoreAdherenceCode.CLEAN_WASHOUT -> GridState.CycleOff
            CoreAdherenceCode.FUTURE_PLANNED -> GridState.FuturePlanned
            CoreAdherenceCode.UNSCHEDULED_EXTRA, CoreAdherenceCode.INACTIVE -> null
        }
        return if (coded == GridState.Complete && day.titrationStepUpLabel != null) GridState.StepUp else coded
    }

    /**
     * The grid over the Core calendar's days, trimmed to the first and last day anything was due. A day inside that span
     * with nothing due draws the quiet off-dot (the Slice-1 Android grid has no blank glyph); the drawer names it.
     */
    fun adherenceGrid(src: JournalSource): AdherenceGridSpec? {
        val adherence = src.adherence ?: return null
        val days = adherence.days.sortedBy { it.dayIso }
        val scheduled = days.indices.filter { gridState(days[it]) != null }
        if (scheduled.isEmpty()) return null
        val span = days.subList(scheduled.first(), scheduled.last() + 1)
        val cells = span.map { LocalDate.parse(it.dayIso) to (gridState(it) ?: GridState.CycleOff) }
        return AdherenceGridSpec("door2.adherence", cells, "Dose adherence, ${takenCount(adherence)} of ${adherence.totalDueItems} doses taken")
    }

    /**
     * Doses taken across the calendar, as the core counts them. Today stays planned while a dose can still be taken, so the
     * days cannot be added up: today's taken doses would be left out.
     */
    fun takenCount(summary: AdherenceSummaryDto): Int = summary.totalTakenItems

    /** Single-source adherence pair `(taken, total)` derived strictly from [AdherenceSummaryDto]. */
    fun adherenceRatio(summary: AdherenceSummaryDto?): Pair<Int, Int>? =
        summary?.takeIf { it.totalDueItems > 0 }?.let { takenCount(it) to it.totalDueItems }

    /** Formatted adherence ratio (`"12/13"` or `"12 / 13"`) from the same [adherenceRatio] source of truth. */
    fun adherenceRatioText(summary: AdherenceSummaryDto?, spaced: Boolean = false): String? =
        adherenceRatio(summary)?.let { (taken, total) -> if (spaced) "$taken / $total" else "$taken/$total" }

    /** The day drawer for [date]: planned vs taken, unscheduled, timing and sites, or `Nothing scheduled`. */
    data class DayDrawer(val title: String, val lines: List<Pair<String, String>>, val isFuture: Boolean, val byHand: String? = null)

    /** What was logged by hand on [day], for a day that reads missed. Each dose is named by what is stored under its id. */
    fun missedDayByHand(src: JournalSource, day: AdherenceDayDto): String? {
        if (gridState(day) != GridState.Missed) return null
        return loggedByHandLine(day.loggedByHand, LocalDate.parse(day.dayIso), src.zone) { dose ->
            src.doses.firstOrNull { it.id == dose.doseId }?.let { shortName(it.compoundId) }
        }
    }

    fun dayDrawer(src: JournalSource, date: LocalDate): DayDrawer {
        val day = src.adherence?.days?.firstOrNull { it.dayIso == date.toString() }
        val future = date.isAfter(src.today)
        val title = JournalFormat.monthDay(date)
        if (day == null) return DayDrawer(title, listOf("Status" to "Nothing scheduled"), future)
        val state = gridState(day)
        val status = when {
            day.stateCode == CoreAdherenceCode.FUTURE_PLANNED -> "Planned"
            state == null -> "Nothing scheduled"
            else -> state.spoken.replaceFirstChar { it.titlecase(Locale.US) }
        }
        val lines = buildList {
            add("Status" to status)
            if (day.dueCount > 0) {
                val nothingYet = day.stateCode == CoreAdherenceCode.FUTURE_PLANNED && day.takenCount == 0
                add("Taken" to "${day.takenCount} of ${day.dueCount}" + if (nothingYet) " planned" else "")
            }
            if (day.unscheduledCount > 0) add("Unscheduled" to "${day.unscheduledCount} logged")
            day.meanTimingDeltaMinutes?.let { add("Timing" to "${JournalFormat.signed(it, 0)} min") }
            if (day.sitesUsed.isNotEmpty()) add("Sites" to day.sitesUsed.joinToString(", ") { siteLabel(it) })
            day.titrationStepUpLabel?.let { add("Step up" to it) }
        }
        return DayDrawer(title, lines, future, missedDayByHand(src, day))
    }

    // ------------------------------------------------------------------ vial bench

    /** One lot on the bench, every figure the Core scored: mass and volume printed apart, never one for the other. */
    data class VialLine(
        val id: String,
        val compoundId: String,
        val title: String,
        val concentration: String,
        val remaining: String,
        val draw: String?,
        val dosesLeft: String?,
        val runsOut: String?,
        val useBy: String?,
        /** `Low`, `Empty`, `Expired`: each also a shape in the UI, never colour alone. */
        val flags: List<String>,
    ) {
        val spoken: String get() = listOfNotNull(title, concentration, remaining, draw, dosesLeft, runsOut, useBy, flags.joinToString(", ").ifEmpty { null }).joinToString(", ")
    }

    /** A reconstituted vial is good for 28 days (the `InventoryLotStatus` expiry the Core wrote). */
    const val RECONSTITUTED_SHELF_DAYS = 28

    /** The recorded quantity, including stock counted in pieces rather than a dose unit. */
    private fun leftInVial(lot: Lot): String {
        if (!lot.remainingAmount.isFinite()) return "Amount left not recorded"
        val left = GooseFormatter.vialBalance(lot.remainingAmount, lot.unitLabel)
        val full = lot.initialAmount?.let { GooseFormatter.vialBalance(it, lot.unitLabel) }
            ?: return "${left.text} left"
        return if (DoseUnit.entries.any { it.symbol == lot.unitLabel }) "${left.text} left of ${full.text}"
        else "${left.parts.first().number} of ${full.text} left"
    }

    fun vialLines(src: JournalSource): List<VialLine> = src.lots.map { lot ->
        val draw = GooseFormatter.vialDraw(lot.u100UnitsPerDose, lot.u100UnitsPerDose?.div(100.0), vial = lot.label, strength = lot.strengthPerMl, strengthUnit = lot.strengthUnit)
        VialLine(
            id = lot.id,
            compoundId = canonical(lot.compoundId),
            title = lot.label,
            concentration = draw.strength?.text ?: "Concentration not set",
            remaining = leftInVial(lot),
            // The vial's name and its strength stand right above.
            draw = if (draw.hasDraw) "${draw.value.text}, ${draw.line}" else null,
            dosesLeft = lot.remainingDoses?.let { if (it == 1) "1 dose left" else "$it doses left" },
            runsOut = lot.depletionDayIso?.let { "Runs out ${JournalFormat.monthDay(LocalDate.parse(it))}" },
            useBy = lot.lastDayIso?.let { "${if (lot.isExpired) "Expired, use" else "Use"} by ${GooseFormatter.shortDate(LocalDate.parse(it), src.today)}" },
            flags = listOfNotNull("Empty".takeIf { lot.isEmpty }, "Expired".takeIf { lot.isExpired }, "Low".takeIf { lot.isLow && !lot.isEmpty }),
        )
    }
}

/** The names Journal's old pages call. Each date, time and half-life asks [GooseFormatter]. */
internal object JournalFormat {
    fun number(value: Double, digits: Int): String = String.format(Locale.US, "%.${digits}f", value)

    /** What [level] prints for a level too small to show at four decimals: never `0`, because it is not zero. */
    const val BELOW_PRINTABLE_LEVEL = GooseLevelFormat.BELOW_PRINTABLE_LEVEL

    /**
     * One PK level in its compound's own unit, as **both phones** print it (`GooseFormat.level`, iOS
     * `Screens/Journal/JournalModels.swift`): [GooseLevelFormat.level], which holds the rule and its reasons. It lives
     * in the design system so a plot's own reading prints a level by the same rule without calling this package.
     */
    fun level(value: Double): String = GooseLevelFormat.level(value)

    fun signed(value: Double, digits: Int = 1): String = when {
        value > 0 -> "+" + number(value, digits)
        value < 0 -> "−" + number(-value, digits)
        else -> number(0.0, digits)
    }

    /** A half-life: `5.5 h`, `7 days`. */
    fun hours(h: Double): String = GooseFormatter.halfLife(h).text

    /** A logged dose's time on the clock it was logged on: `21:00`, or `21:00 local time` when that is not the clock [here]. */
    fun doseClock(dose: JournalPage.LoggedDose, here: ZoneId): String =
        GooseFormatter.doseTime(dose.takenAtEpochSec, here, dose.utcOffsetSeconds)

    /** `21:07` */
    fun clock(epochSec: Long, zone: ZoneId): String = GooseFormatter.time(epochSec, zone)

    /** `22 Dec` */
    fun monthDay(date: LocalDate): String = GooseFormatter.axisDate(date)

    /** `December 2026` */
    fun monthYear(date: LocalDate): String = GooseFormatter.month(date.year, date.monthValue)

    /** The `04:00` biological day [epochSec] belongs to in [zone]. */
    fun bioDay(epochSec: Long, zone: ZoneId): LocalDate =
        com.noop.domain.logicalDay(Instant.ofEpochSecond(epochSec), zone)

    /** A lane holding more compounds gets more height, up to three compounds' worth. */
    fun laneHeight(curves: Int): Dp = when (curves.coerceIn(1, 3)) {
        1 -> 56.dp
        2 -> 72.dp
        else -> 96.dp
    }
}

internal fun String.trimDecimal(): String = if (contains('.')) trimEnd('0').trimEnd('.') else this
