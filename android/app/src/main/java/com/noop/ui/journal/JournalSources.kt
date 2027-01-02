package com.noop.ui.journal

import com.noop.biohack.DoseEvent
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.data.DoseUnitCode
import com.noop.data.DueDay
import com.noop.data.GoldenSnapshot
import com.noop.data.GoldenSnapshotContract
import com.noop.data.GoldenSnapshotV4Dto
import com.noop.data.InventoryLotDto
import com.noop.data.RouteCode
import com.noop.prefs.UnitSystem
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.ui.presenter.DosesUiModel
import com.noop.ui.capture.exactAmountText
import com.noop.ui.today.TodayAtBed
import com.noop.ui.today.fixtureVialLine
import com.noop.ui.today.nextInWords
import com.noop.ui.today.stepProgress
import com.noop.ui.today.vialLine
import com.noop.biohack.pk.DoseSchedule
import java.time.ZoneId

/**
 * The two ways a [JournalPage.JournalSource] is filled.
 *
 * - [fromGolden]: a golden fixture, every Door-2 field written by the Swift Core into the file.
 * - [fromLive]: what `JournalPresenter` loaded for the day, including the Core's journal answers
 *   (`DueReads`: `biohack.dueGroups` slots, steps, sites and vials; `JournalCoreReads`: `biohack.vialLots` scored lots, programs with
 *   `biohack.programHorizon` adherence, `biohack.programResponseRollup` rollups and `biohack.adherenceCalendar`).
 *   Where the native Core did not answer, lots are the store's supply rows, unscored, and programs Android's own
 *   `pk_programs`, and each page says `Calibrating` rather than inventing a Core-scored number.
 */
internal object JournalSources {

    fun unitSymbol(code: DoseUnitCode): String = when (code) {
        DoseUnitCode.MCG -> "µg"
        DoseUnitCode.MG -> "mg"
        DoseUnitCode.G -> "g"
        DoseUnitCode.ML -> "mL"
        DoseUnitCode.IU -> "IU"
    }

    fun route(code: RouteCode): Route = Route.valueOf(code.name)

    fun lot(dto: InventoryLotDto, strength: CoreGoose.DrawStrengthDto? = null): JournalPage.Lot = JournalPage.Lot(
        id = dto.id, compoundId = dto.compoundId, label = dto.label, unitLabel = dto.unitLabel,
        remainingAmount = dto.remainingAmount, initialAmount = dto.initialAmount,
        strengthPerMl = strength?.perMl ?: dto.concentrationMgPerMl,
        strengthUnit = strength?.let { DoseUnit.valueOf(it.unit.name) } ?: DoseUnit.MG, remainingDoses = dto.remainingDoses,
        u100UnitsPerDose = dto.u100UnitsPerDose, lastDayIso = dto.lastDayIso,
        depletionDayIso = dto.depletionDayIso, isLow = dto.isLow, isEmpty = dto.isEmpty, isExpired = dto.isExpired,
    )

    /** A golden fixture, field for field. */
    fun fromGolden(s: GoldenSnapshot): JournalPage.JournalSource {
        val peaks = s.substances.rivers.associate { JournalPage.canonical(it.compoundId) to it.peakCanonical }
        val overlayPeaks = s.pkOverlay.lanes.associate { JournalPage.canonical(it.compoundId) to it.peakCanonical }
        return JournalPage.JournalSource(
            origin = JournalPage.Origin.Fixture,
            nowEpochSec = s.substances.nowEpochSec,
            zone = ZoneId.of(s.timeZoneId),
            bedtimeEpochSec = s.today.bedtimeEpochSec,
            onBoard = s.substances.onBoard.map { o ->
                val id = JournalPage.canonical(o.compoundId)
                JournalPage.OnBoardLevel(
                    compoundId = id, unitLabel = o.displayUnitLabel, activeNowCanonical = o.activeNowCanonical,
                    peakCanonical = peaks[id] ?: overlayPeaks[id], halfLifeHours = o.halfLifeHours,
                    clearBelowEpochSec = o.clearBelowEpochSec, leftOutText = o.dosesLeftOut?.text,
                )
            },
            overlay = JournalPage.OverlayCurves(s.pkOverlay.lanes.map { lane ->
                JournalPage.OverlayCurves.Curve(lane.compoundId, s.pkOverlay.epochsSec, lane.percentOfPeak, lane.peakCanonical)
            }),
            due = s.today.dueGroups.map { g ->
                JournalPage.DueStack(
                    id = g.id, title = g.title, dueAtEpochSec = g.dueAtEpochSec, dueLabel = null,
                    phase = com.noop.ui.today.DueRows.phaseWithoutCore(g.dueAtEpochSec, s.today.nowEpochSec),
                    items = g.items.map { i ->
                        JournalPage.DueStack.Item(i.compoundId, i.compoundName, i.amount, unitSymbol(i.unit), route(i.route), i.recommendedSite, fixtureVialLine(i.compoundId, s.substances.inventoryLots))
                    },
                )
            },
            doses = s.today.doseMarks.mapIndexed { idx, m ->
                JournalPage.LoggedDose("mark.$idx", m.compoundId, null, "", m.takenAtEpochSec, null)
            },
            lots = s.substances.inventoryLots.map { lot(it) },
            programs = s.substances.programs,
            rollups = s.programRollups,
            schedules = emptyList(),
            adherence = s.adherenceSummary,
            dayCore = JournalPage.DayCore(
                caffeineAtBedtimeMg = s.today.caffeine.atBedtimeMg,
                bedtimeEpochSec = s.today.bedtimeEpochSec,
                windowStartEpochSec = s.today.streamWindowStartEpochSec,
                windowEndEpochSec = s.today.streamWindowEndEpochSec,
                channels = s.today.channels.map { c ->
                    JournalPage.DayChannel(
                        JournalPage.canonical(c.compoundId), GoldenSnapshotContract.samples(c.rawCanonicalSamples).toList(),
                        c.slot, GoldenSnapshotContract.samples(c.samples).toList(),
                    )
                },
            ),
        )
    }

    /** A v4 golden fixture (`schemaVersion = 4`), carrying full pre-truncation channel membership, site rings, and vial bench lots. */
    fun fromGoldenV4(s: GoldenSnapshotV4Dto): JournalPage.JournalSource {
        val peaks = s.substances.rivers.associate { JournalPage.canonical(it.compoundId) to it.peakCanonical }
        val overlayPeaks = s.pkOverlay.lanes.associate { JournalPage.canonical(it.compoundId) to it.peakCanonical }
        val m = s.today.membership
        return JournalPage.JournalSource(
            origin = JournalPage.Origin.Fixture,
            nowEpochSec = s.substances.nowEpochSec,
            zone = ZoneId.of(s.timeZoneId),
            bedtimeEpochSec = s.today.bedtimeEpochSec,
            onBoard = s.substances.onBoard.map { o ->
                val id = JournalPage.canonical(o.compoundId)
                JournalPage.OnBoardLevel(
                    compoundId = id, unitLabel = o.displayUnitLabel, activeNowCanonical = o.activeNowCanonical,
                    peakCanonical = peaks[id] ?: overlayPeaks[id], halfLifeHours = o.halfLifeHours,
                    clearBelowEpochSec = o.clearBelowEpochSec, leftOutText = o.dosesLeftOut?.text,
                )
            },
            overlay = JournalPage.OverlayCurves(s.pkOverlay.lanes.map { lane ->
                JournalPage.OverlayCurves.Curve(lane.compoundId, s.pkOverlay.epochsSec, lane.percentOfPeak, lane.peakCanonical)
            }),
            due = s.today.dueGroups.map { g ->
                JournalPage.DueStack(
                    id = g.id, title = g.title, dueAtEpochSec = g.dueAtEpochSec, dueLabel = null,
                    phase = com.noop.ui.today.DueRows.phaseWithoutCore(g.dueAtEpochSec, s.today.nowEpochSec),
                    items = g.items.map { i ->
                        JournalPage.DueStack.Item(i.compoundId, i.compoundName, i.amount, unitSymbol(i.unit), route(i.route), i.recommendedSite, fixtureVialLine(i.compoundId, s.substances.inventoryLots))
                    },
                )
            },
            doses = s.today.doseMarks.mapIndexed { idx, dm ->
                JournalPage.LoggedDose("mark.$idx", dm.compoundId, null, "", dm.takenAtEpochSec, null)
            },
            lots = s.substances.inventoryLots.map { lot(it) },
            programs = s.substances.programs,
            rollups = emptyList(),
            schedules = emptyList(),
            adherence = s.adherenceSummary,
            dayCore = JournalPage.DayCore(
                caffeineAtBedtimeMg = s.today.caffeine.atBedtimeMg,
                bedtimeEpochSec = s.today.bedtimeEpochSec,
                windowStartEpochSec = s.today.streamWindowStartEpochSec,
                windowEndEpochSec = s.today.streamWindowEndEpochSec,
                channels = s.today.channels.map { c ->
                    JournalPage.DayChannel(
                        JournalPage.canonical(c.compoundId), GoldenSnapshotContract.samples(c.rawCanonicalSamples).toList(),
                        c.slot, GoldenSnapshotContract.samples(c.samples).toList(),
                    )
                },
            ),
            membership = JournalPage.ChannelMembership(
                eligibleDrawableIds = m.eligibleDrawableIds,
                onBoardIds = m.onBoardIds,
                sampledChannelIds = m.sampledChannelIds,
                omittedChannelIds = m.omittedChannelIds,
                ringedIds = m.ringedIds,
                intakeOnlyIds = m.intakeOnlyIds,
                headlineSummary = m.headlineSummary,
            ),
            siteRings = s.substances.siteRings,
            vialBenchLots = s.vialBench?.lots.orEmpty(),
        )
    }

    /** Today's Core answer, as the Doses projections read it. */
    fun dayCore(core: CoreGooseWire.CoreTodaySnapshot): JournalPage.DayCore = JournalPage.DayCore(
        caffeineAtBedtimeMg = core.caffeineAtBedtimeMg,
        bedtimeEpochSec = core.bedtimeEpochSec,
        windowStartEpochSec = core.windowStartEpochSec,
        windowEndEpochSec = core.windowEndEpochSec,
        channels = core.channels.map { c ->
            JournalPage.DayChannel(
                JournalPage.canonical(c.compoundId), c.rawCanonicalSamples.values.toList(), c.slot, c.samples.values.toList(),
            )
        },
    )

    /** The same record from the at-bed answer both doors read (`TodayCaffeineAtBed.forDay`). */
    fun dayCore(atBed: TodayAtBed): JournalPage.DayCore = JournalPage.DayCore(
        caffeineAtBedtimeMg = atBed.mgAtBed,
        bedtimeEpochSec = atBed.bedtimeEpochSec,
        windowStartEpochSec = atBed.windowStartEpochSec,
        windowEndEpochSec = atBed.windowEndEpochSec,
        channels = atBed.channels,
    )

    /** One logged dose as the Doses deck reads it: the amount verbatim, or none for an unrecorded dose (`DC-P3FBW-216`). */
    fun loggedDose(d: DoseEvent): JournalPage.LoggedDose = JournalPage.LoggedDose(
        id = d.id, compoundId = d.compoundId,
        amount = if (d.doseUnknown) null else d.doseAmount, unit = d.doseUnit.symbol,
        takenAtEpochSec = d.takenAtEpochSec, route = d.route, unrecorded = d.doseUnknown, utcOffsetSeconds = d.utcOffsetSeconds,
    )

    /** A supply row as it is stored, with nothing scored: no strength, draw or doses left. */
    private fun supplyRow(item: PkInventoryItem): JournalPage.Lot = JournalPage.Lot(
        id = "inventory.${item.compoundId}", compoundId = item.compoundId, label = JournalPage.shortName(item.compoundId),
        unitLabel = item.unitLabel, remainingAmount = item.remainingAmount, initialAmount = null,
        strengthPerMl = null, remainingDoses = null, u100UnitsPerDose = null,
        lastDayIso = null, depletionDayIso = null, isLow = item.isLowSupply,
        isEmpty = item.remainingAmount <= 0.0, isExpired = false,
    )

    /**
     * The day's open slots, stacked as the core groups them (`biohack.dueGroups`): a program's or a recipe's doses due at
     * one time. The instant, the site and the vial are the core's. A dose with several usable vials stands alone, so the
     * others can be taken without it, and so does one in no group.
     */
    fun liveDue(suggestions: List<PkScheduledDoseSuggestion>, groups: List<com.noop.data.DueGroupDto>): List<JournalPage.DueStack> {
        val groupOf = groups.flatMap { group -> group.items.map { it.slotKey to group } }.toMap()
        fun coreGroup(s: PkScheduledDoseSuggestion) = s.slot?.takeIf { it.usableVials.size <= 1 }?.let { groupOf[it.slotKey] }
        // Split by time as well, so that one tap never takes a dose whose time has not come.
        return suggestions.groupBy { s -> (coreGroup(s)?.id ?: s.slot?.slotKey ?: s.scheduleId) to s.scheduledEpochSec }.map { (key, group) ->
            val at = key.second
            JournalPage.DueStack(
                id = "due." + group.joinToString("+") { it.scheduleId },
                title = coreGroup(group.first())?.title?.takeIf { group.size > 1 } ?: group.first().compoundName,
                dueAtEpochSec = at, dueLabel = group.first().dueLabel.takeIf { at == null && it.isNotBlank() },
                phase = group.first().slot?.phase,
                items = group.map {
                    JournalPage.DueStack.Item(
                        it.compoundId, it.compoundName, it.quantity.amount, it.quantity.unit.symbol, it.route, it.slot?.site, it.slot?.vialLine(),
                        it.slot?.loggedByHand.orEmpty(),
                    )
                },
            )
        }
    }

    /**
     * When a schedule with no slot today next has one, `Next in 5 days`, from the core's plan (`forecasts`). The deck prints
     * it, and the due rows leave it out.
     */
    fun liveNext(due: DueDay?, forecasts: List<CoreGooseWire.CoreSubstancesSnapshot.Forecast>, nowEpochSec: Long): List<JournalPage.DueStack> {
        val open = due?.items.orEmpty().map { it.scheduleId }.toSet()
        return forecasts.filter { it.scheduleId !in open }.mapNotNull { plan ->
            val state = due?.states?.get(plan.scheduleId) ?: return@mapNotNull null
            val at = plan.plannedDoseEpochsSec.filter { it > nowEpochSec }.minOrNull() ?: return@mapNotNull null
            val name = JournalPage.shortName(plan.compoundId)
            JournalPage.DueStack(
                id = "next.${plan.scheduleId}", title = name, dueAtEpochSec = null, dueLabel = nextInWords(at, nowEpochSec),
                items = listOf(JournalPage.DueStack.Item(plan.compoundId, name, state.amount, unitSymbol(state.unit), null, null)),
            )
        }
    }

    /** Each active schedule with the step the core says it is in. */
    fun liveSchedules(schedules: List<DoseSchedule>, states: Map<String, CoreBiohack.ScheduleStateWire>): List<JournalPage.ScheduleFacts> =
        schedules.filter { it.active }.map { s ->
            val state = states[s.id]
            JournalPage.ScheduleFacts(
                id = s.id, compoundId = s.compoundId, stepCount = s.steps.size,
                currentStepLabel = state?.stepLabel,
                intervalHours = (s.steps.firstOrNull { it.stepIndex == state?.stepIndex } ?: s.steps.minByOrNull { it.stepIndex })?.intervalHours ?: 24.0,
                stepProgress = state?.stepProgress(),
                stepDose = state?.let { "${exactAmountText(it.amount)} ${unitSymbol(it.unit)}" },
                programId = s.programId,
            )
        }

    /** The live Doses day the presenter loaded. */
    fun fromLive(model: DosesUiModel, zone: ZoneId, massSystem: UnitSystem = UnitSystem.METRIC): JournalPage.JournalSource {
        val core = model.coreSubstances
        val clear = core?.onBoard.orEmpty().associate { JournalPage.canonical(it.compoundId) to it.clearBelowEpochSec }
        val leftOut = core?.onBoard.orEmpty().associate { JournalPage.canonical(it.compoundId) to it.dosesLeftOut?.text }
        val tracks = model.tracks
        // The rows of "On board" are the core's, and no other compound has one.
        val onBoard = clear.keys
        return JournalPage.JournalSource(
            origin = JournalPage.Origin.Live,
            nowEpochSec = model.nowEpochSec,
            zone = zone,
            bedtimeEpochSec = model.bedtimeEpochSec,
            onBoard = tracks.filter { JournalPage.canonical(it.compoundId) in onBoard }.map { t ->
                JournalPage.OnBoardLevel(
                    compoundId = JournalPage.canonical(t.compoundId), unitLabel = t.unitLabel,
                    activeNowCanonical = t.activeNowCanonical, peakCanonical = t.peakCanonical.takeIf { it > 0 },
                    halfLifeHours = t.halfLifeHours, clearBelowEpochSec = clear[JournalPage.canonical(t.compoundId)],
                    leftOutText = leftOut[JournalPage.canonical(t.compoundId)],
                )
            },
            overlay = JournalPage.OverlayCurves(tracks.mapIndexed { idx, t ->
                JournalPage.OverlayCurves.Curve(
                    compoundId = t.compoundId,
                    epochsSec = t.normalizedSamples.indices.map { t.startEpochSec + it * t.stepSec },
                    percentOfPeak = t.normalizedSamples.map { it * 100.0 },
                    peakCanonical = t.peakCanonical.takeIf { it > 0 },
                )
            }),
            due = liveDue(model.scheduledSuggestions, model.due?.groups.orEmpty()) + liveNext(model.due, model.coreSubstances?.forecasts.orEmpty(), model.nowEpochSec),
            doses = model.allDoses.map(::loggedDose),
            // Core-scored lots (strength, draw, doses left, runs-out, use-by) when the Core answered, else supply rows.
            lots = model.journalCore.lots.takeIf { it.isNotEmpty() }?.map { lot(it, model.journalCore.strengths[it.id]) } ?: model.inventory.map(::supplyRow),
            programs = model.journalCore.programs,
            rollups = model.journalCore.rollups,
            schedules = liveSchedules(model.snapshot24h?.activeSchedules.orEmpty(), model.due?.states.orEmpty()),
            massSystem = massSystem,
            adherence = model.journalCore.adherence,
            dayCore = model.todayCore,
            levelAtEpochSec = model.levelAtEpochSec,
            almostGoneIds = core?.almostGoneIds.orEmpty(),
            withoutLevelIds = core?.withoutLevelIds.orEmpty(),
        )
    }
}
