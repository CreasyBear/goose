import GooseCore
import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI

/// Journal as data: what the Doses, Programs, Vial Bench, Adherence and Behaviours pages draw, projected from
/// the Swift Core's snapshots and engines. Nothing here solves a curve, a titration step or a vial: every number is a
/// Core field (`SubstancesSnapshot`, `PkOverlaySnapshot`, `InventoryLotStatus`, `AdherenceCalendarEvaluator`,
/// `PkHorizonEngine`), copied or formatted. The projections are pure, so `JournalContractTests` checks them
/// against the golden fixtures without a window.
enum JournalPage {
    // MARK: - One compound palette

    /// `compoundId`'s exact palette tint (`GooseCompoundTints`): the bundle's de-collided slot, else its catalogue slot.
    /// The deck's dot, its LED meter and the hero's curve all paint this one tint, the same RGB Today and Trends use.
    static func role(_ compoundId: String, slots: [String: Int]) -> GooseSeriesTint {
        GooseCompoundTints.tint(compoundId, slots: slots)
    }

    static func canonical(_ id: String) -> String { DoseDueSlots.canonicalCompoundId(id) }

    /// Every dose the bundle carries, once each: today's, the river's and the Trends window's.
    static func allDoses(_ bundle: GooseSnapshotBundle) -> [GooseDoseRecord] {
        var seen = Set<String>()
        return (bundle.inputs.today.doses + bundle.inputs.substances.doses + bundle.inputs.trends.doses)
            .filter { seen.insert($0.id.isEmpty ? "\($0.compoundId)@\($0.takenAtEpochSec)" : $0.id).inserted }
    }

    // MARK: - One peak

    /// The one denominator for every `% of peak` and every meter on Doses: each compound's highest modelled level, in
    /// its display unit, across the Core streams the page draws. Those are the river window
    /// (`SubstancesSnapshot.River.peakCanonical`, 512 samples, the window the `7 d` chart shows), today's day stream
    /// (`TodaySnapshot.channels`, 512 samples) and the overlay (`PkOverlaySnapshot.Lane.peakCanonical`, coarse, so it
    /// only matters where nothing finer has the compound). Every source is `GoosePkSampling.levels` in
    /// `GoosePkSampling.displayUnitLabel`, so taking the highest compares like with like. Keyed by canonical id.
    static func peaks(_ bundle: GooseSnapshotBundle) -> [String: Double] {
        var best: [String: Double] = [:]
        func offer(_ id: String, _ value: Double) {
            guard value.isFinite, value > 0 else { return }
            best[canonical(id)] = max(best[canonical(id)] ?? 0, value)
        }
        for river in bundle.substances.rivers { offer(river.compoundId, river.peakCanonical) }
        for channel in bundle.today.channels {
            offer(channel.compoundId, channel.rawCanonicalSamples.values.lazy.filter(\.isFinite).map(Double.init).max() ?? 0)
        }
        for lane in bundle.pkOverlay.lanes { offer(lane.compoundId, lane.peakCanonical) }
        return best
    }

    /// `true` when `text` prints as zero (`"0"`, `"0.0"`, `"0.00"`). To ask whether anything is left, test the number itself.
    static func printsZero(_ text: String) -> Bool {
        !text.isEmpty && text.allSatisfy { $0 == "0" || $0 == "." || $0 == "," }
    }

    /// A level now, as the one formatter writes it. The core solves in mg, mL or IU; the level starts in the unit the compound
    /// is dosed in, so BPC-157 reads `250 µg est.` and not `0.25 mg est.` Alcohol is a concentration and stays in g/dL, and a
    /// compound with only phases has a share of its strongest one, which is no amount.
    static func levelReadout(_ item: SubstancesSnapshot.OnBoard, in bundle: GooseSnapshotBundle) -> GooseReadout {
        levelReadout(item.activeNowCanonical, solvedIn: item.displayUnitLabel, of: item.compoundId, in: bundle)
    }

    /// A level at any moment, by the same rule. The dial, the plots and the rows all write theirs with it.
    static func levelReadout(_ level: Double, solvedIn label: String, of compoundId: String, in bundle: GooseSnapshotBundle) -> GooseReadout {
        if label.hasPrefix("%") { return GooseFormatter.percent(level) }
        // A label that names no unit is never read as mg.
        guard let (measure, factor) = JournalPage.measure(compoundId, solvedIn: label, in: bundle) else { return GooseFormatter.amount(nil, unit: nil) }
        return measure.readout(level * factor)
    }

    /// What a compound's level is written in, and what turns the unit the core solved it in into that one. Nothing for a share of a
    /// strongest phase, which is no amount.
    static func measure(_ compoundId: String, solvedIn label: String, in bundle: GooseSnapshotBundle) -> (measure: GooseLevelMeasure, factor: Double)? {
        if label == "g/dL" { return (.bloodAlcohol, 1) }
        guard let solved = DoseUnit(code: label) else { return nil }
        let unit = bundle.compounds.spec(compoundId)?.defaultDose.unit.sameFamily(as: solved) ?? solved
        return (.dose(unit), solved.toCanonicalFactor / unit.toCanonicalFactor)
    }

    /// The compounds on board as the core lists them (`substances.onBoard`), in the order of the day's channels. Every
    /// count and every list of what is on board is this one (SHARED-044).
    static func onBoard(_ bundle: GooseSnapshotBundle) -> [SubstancesSnapshot.OnBoard] {
        let rank = Dictionary(bundle.today.channels.enumerated().map { (canonical($0.element.compoundId), $0.offset) },
                              uniquingKeysWith: min)
        return bundle.substances.onBoard.sorted {
            let a = rank[canonical($0.compoundId)] ?? .max, b = rank[canonical($1.compoundId)] ?? .max
            return a == b ? $0.compoundId < $1.compoundId : a < b
        }
    }

    /// The line under those lists for what the core calls almost gone; nil when there is nothing to name.
    static func almostGoneLine(_ bundle: GooseSnapshotBundle) -> String? {
        let customs = bundle.inputs.today.customCompounds
        return GooseFormatter.almostGone(bundle.onBoardAnswer.almostGoneIds.map { GooseSnapshotStore.compoundShortName($0, customs: customs) })
    }

    // MARK: - Bed hero (Now)

    /// The number that leads `Now`: what will still be on board at bed. It is the value Today's dial footer prints
    /// (`TodayHorologyDial.onBoardLine`: `Caffeine · 2 mg at bed`), read from the same Core field
    /// (`TodaySnapshot.caffeine.atBedtimeMg`, solved at `TodaySnapshot.bedtimeEpochSec`) with the same floor and the
    /// same rounding, so the two doors can never disagree.
    struct BedHero: Equatable, Sendable {
        let compoundName: String
        /// `23:00`: the bedtime the value was solved at.
        let bedClock: String
        /// `2`: the dot-matrix numeral.
        let amount: String
        let unit: String

        /// `Caffeine at bed · 23:00`
        var caption: String { "\(compoundName) at bed · \(bedClock)" }
        var spoken: String { "\(compoundName) at bed, \(bedClock): \(amount) \(unit), estimated" }
    }

    /// Today prints the at-bed caffeine from half a milligram; below that it says nothing, and so does this.
    static let bedHeroFloorMg = 0.5

    /// The `Now` hero, or nil when no modelled compound has an amount at bed. Never a zero hero.
    static func bedHero(_ bundle: GooseSnapshotBundle) -> BedHero? {
        let mg = bundle.today.caffeine.atBedtimeMg
        guard mg.isFinite, mg >= bedHeroFloorMg, let amount = TodayHorologyDial.atBedAmount(mg) else { return nil }
        return BedHero(compoundName: GooseSnapshotStore.compoundShortName("caffeine", customs: bundle.inputs.today.customCompounds),
                       bedClock: GooseFormat.clock24(bundle.today.bedtimeEpochSec, bundle.timeZone),
                       amount: amount, unit: "mg")
    }

    // MARK: - Vial lots

    /// The scored lots: the snapshot's own on a fixture or sample, or the live store's evaluated by `LotSupplyEvaluator`.
    static func lots(_ bundle: GooseSnapshotBundle, live: [InventoryLotStatus]?) -> [InventoryLotStatus] {
        live ?? bundle.substances.inventoryLots
    }

    /// `InventoryLotStatus.evaluated` over the live store's lots, presets and schedules: the one function that scores
    /// a lot, so the vial card and the due row's draw can never disagree.
    /// `doses` are what the titrations have counted so far, so the draw is the current step's.
    static func evaluateLots(_ lots: [InventoryLot], presets: [PkPreset], schedules: [DoseSchedule], doses: [ScheduleDose],
                             now: Int64, zone: PkZone) -> [InventoryLotStatus] {
        lots.compactMap {
            try? InventoryLotStatus.evaluated(lot: $0, presets: presets, schedules: schedules, doses: doses, nowEpochSec: now, zone: zone)
        }
    }

    // MARK: - Adherence

    /// Ninety `04:00` biological days from Core (`golden.adherenceSummary` on fixtures, else `bundle.adherenceSummary`).
    static func adherence(_ bundle: GooseSnapshotBundle, golden: GooseGoldenSnapshot?,
                          schedules: [GooseScheduleRecord]) -> AdherenceCalendarSnapshot {
        golden?.adherenceSummary ?? bundle.adherenceSummary
    }

    /// The records as the events the Core's adherence and rollup engines read.
    static func doseEvents(_ records: [GooseDoseRecord]) -> [DoseEvent] {
        records.compactMap { GooseLiveInputs.event($0, compounds: GooseCompoundResolver()) }
    }

    // MARK: - Programs

    /// The program kind a schedule's own shape says it is: washout phases make a trial, a cycle mask a cycle, more
    /// than one active step a titration, anything else a daily stack.
    static func kind(of schedule: GooseScheduleRecord) -> ProgramCardSpec.Kind {
        ProgramEditorShape.kind(of: schedule)
    }

    static func kind(of program: ProgramSummary) -> ProgramCardSpec.Kind {
        switch program.kind {
        case .stack: (program.cycleOffDays ?? 0) > 0 ? .onOffCycle : .dailyStack
        case .titration: .steppedTitration
        case .cycle: .onOffCycle
        case .nof1Trial: .nOf1Trial
        }
    }

    /// One card per program the Core rolled up (fixture or live), per stored program, and per schedule outside any program.
    /// The phase line comes from `PkHorizonEngine` (`HorizonDayBand`: step label, `ON_DAY` / `CYCLE_OFF` / `WASHOUT`),
    /// which advances a titration only on logged doses (`ACTUAL_DOSE_ALIGNED`), never on the calendar alone.
    static func programCards(_ bundle: GooseSnapshotBundle, golden: GooseGoldenSnapshot?,
                             schedules: [GooseScheduleRecord]) -> [ProgramCardSpec] {
        // The fixture's own rollups, else the coordinator's live `ProgramResponseRollup` read (one source of truth).
        let rollups = golden?.programRollups ?? bundle.programRollups
        let programs = bundle.substances.programs.isEmpty ? (golden?.substances.programs ?? []) : bundle.substances.programs
        var cards: [ProgramCardSpec] = []
        var covered = Set<String>()
        for program in programs {
            let owned = schedules.filter { $0.programId == program.id }
            covered.formUnion(owned.map(\.id))
            let phase = owned.lazy.compactMap { horizon($0, bundle: bundle) }.first
            let rollup = rollups.first { $0.programId == program.id }
            let action = CoreAction("program.open.\(program.id)", "Open \(program.title)")
            if let rollup {
                cards.append(ProgramCardSpec(rollup: rollup, kind: kind(of: program), cadence: phase?.cadence,
                                             phase: phase?.peakTrough, action: action))
            } else {
                cards.append(ProgramCardSpec(id: program.id, title: program.title, kind: kind(of: program),
                                             cadence: phase?.cadence ?? program.trialStatusBadge, phase: phase?.peakTrough,
                                             adherencePct: program.adherencePct, doses: program.adherence.map { ($0.taken, $0.due) },
                                             baseline: .calibrating, action: action))
            }
        }
        for schedule in schedules where !covered.contains(schedule.id) && (schedule.active ?? true) {
            let phase = horizon(schedule, bundle: bundle)
            cards.append(ProgramCardSpec(id: schedule.id, title: GooseSnapshotStore.compoundName(schedule.compoundId, customs: bundle.inputs.today.customCompounds),
                                         kind: kind(of: schedule), cadence: phase?.cadence ?? cadence(schedule, in: bundle),
                                         phase: phase?.peakTrough,
                                         baseline: .calibrating,
                                         action: CoreAction("program.open.\(schedule.id)", "Open schedule")))
        }
        return cards
    }

    /// Where a schedule stands on the bundle's day, from the core's one resolver (`ScheduleProgress`): a titration moves on
    /// when the doses of its step are logged, never by date. Nil before it starts.
    static func state(_ record: GooseScheduleRecord, in bundle: GooseSnapshotBundle) -> ScheduleState? {
        guard let schedule = try? record.schedule() else { return nil }
        let zone = bundle.inputs.today.zone.pkZone
        return ScheduleProgress(schedule: schedule, doses: allDoses(bundle).map { ScheduleDose($0) }, zone: zone)
            .state(on: DoseDueSlots.logicalDay(nowSec: bundle.today.nowEpochSec, zone: zone))
    }

    /// `Step 2 · 5 mg · 3 of 4 doses to next step`, `On 3/5`, `Off 1/2`, `Washout · Baseline`.
    static func stepLine(_ state: ScheduleState) -> String {
        let cycle = state.cycleDay.flatMap { day in state.cycleLength.map { "\(day)/\($0)" } }
        switch state.kind {
        case .cycleOff: return cycle.map { "Off \($0)" } ?? "Off day"
        case .washout: return "Washout · \(state.stepLabel)"
        case .onDay: return [state.stepLabel, dosesLine(state), cycle.map { "On \($0)" }].compactMap { $0 }.joined(separator: " · ")
        }
    }

    /// `3 of 4 doses to next step` while the step waits for its doses.
    static func dosesLine(_ state: ScheduleState) -> String? {
        state.dosesLogged.flatMap { logged in state.dosesNeeded.map { "\(logged) of \($0) doses to next step" } }
    }

    /// A schedule's line in the list: the dose of the step it is on now, not of its first.
    static func listLine(_ record: GooseScheduleRecord, in bundle: GooseSnapshotBundle) -> String {
        let state = state(record, in: bundle)
        guard var draft = ScheduleInput(record, zone: bundle.inputs.today.zone.pkZone, allowStepped: true) else { return cadence(record, in: bundle) }
        // A washout has no dose, so its line names the phase and no amount.
        if let state, state.kind == .washout { return stepLine(state) }
        if let state { draft.dose = DoseAmountEntry(DoseQuantity(state.amount, state.unit)) }
        return [draft.summary, state.flatMap(dosesLine)].compactMap { $0 }.joined(separator: " · ")
    }

    /// `Daily · 21:00`, `Weekly`, `Every 3 days`: the current step's own interval, for a schedule the horizon cannot solve.
    static func cadence(_ schedule: GooseScheduleRecord, in bundle: GooseSnapshotBundle) -> String {
        let index = state(schedule, in: bundle)?.stepIndex
        guard let step = schedule.steps.first(where: { $0.stepIndex == index }) ?? schedule.steps.first else { return "No steps" }
        let recurrence = ProgramCadence(intervalHours: step.intervalHours)
        return recurrence?.label ?? "Every \(GooseFormat.number(step.intervalHours, digits: 0) ?? "") h"
    }

    struct HorizonPhase: Sendable {
        let cadence: String
        let peakTrough: ProgramCardSpec.Phase?
        let evaluation: PkHorizonEvaluation
    }

    /// The Core horizon for one schedule over the last 7 and next 14 days, with today's phase line and whether the
    /// curve right now sits nearer today's peak or trough.
    static func horizon(_ record: GooseScheduleRecord, bundle: GooseSnapshotBundle, pastDays: Int = 7,
                        futureDays: Int = 14) -> HorizonPhase? {
        let zone = bundle.inputs.today.zone.pkZone
        let now = bundle.today.nowEpochSec
        guard let schedule = try? record.schedule(),
              let spec = bundle.compounds.spec(record.compoundId) ?? PkCompoundCatalog.findByIdOrAlias(record.compoundId)
        else { return nil }
        let confirmed = allDoses(bundle).filter { canonical($0.compoundId) == spec.id }.compactMap { try? $0.pkInput() }
        guard let eval = try? PkHorizonEngine.evaluateHorizon(
            compound: spec, confirmedDoses: confirmed, schedule: schedule,
            startEpochSec: now - Int64(pastDays) * 86_400, endEpochSec: now + Int64(futureDays) * 86_400,
            asOfEpochSec: now, stepSec: 3_600, mealEpochsSec: bundle.inputs.today.mealEpochsSec, zone: zone)
        else { return nil }
        let today = DoseDueSlots.logicalDay(nowSec: now, zone: zone).description
        let band = eval.days.first { $0.dayIso == today }
        let line = state(record, in: bundle).map(stepLine) ?? ""
        let nowPoint = eval.points.last { $0.epochSec <= now }
        let peakTrough: ProgramCardSpec.Phase? = band.flatMap { band in
            guard let level = nowPoint?.centralCanonical, let peak = band.peakCanonical, let trough = band.troughCanonical, peak > trough
            else { return nil }
            return level - trough >= peak - level ? .peak : .trough
        }
        return HorizonPhase(cadence: line.isEmpty ? cadence(record, in: bundle) : line, peakTrough: peakTrough, evaluation: eval)
    }

    /// The horizon as a sawtooth composite: logged (solid) and projected levels in the compound's own unit, with the
    /// planned doses and today marked.
    static func horizonPlot(_ eval: PkHorizonEvaluation, title: String, role: GooseSeriesTint, now: Int64,
                            timeZone: TimeZone) -> CompositePlotSpec {
        let domain = (eval.startEpochSec * 1_000)...(eval.endEpochSec * 1_000)
        let unit = eval.displayUnit.symbol
        let actual = eval.points.filter { !$0.isProjected }.map {
            PlotSpec.Sample(utcMs: $0.epochSec * 1_000, value: $0.centralCanonical, source: "actual", unit: unit)
        }
        let projected = eval.points.filter(\.isProjected).map {
            PlotSpec.Sample(utcMs: $0.epochSec * 1_000, value: $0.centralCanonical, source: "projected", unit: unit)
        }
        let plot = PlotSpec(mode: .line, domain: domain,
                            lanes: [.init(samples: actual, tint: role), .init(samples: projected, tint: role, comparison: true)],
                            spoken: "\(title) levels, logged then projected")
        var markers: [PlotSpec.VerticalMarker] = []
        if domain.contains(now * 1_000) { markers.append(.init(epochMs: now * 1_000, label: "Now", signal: .lineNow)) }
        // Levels in the compound's own unit: the one level formatter, read at the instant the readout names.
        let lane = CompositePlotSpec.Lane(id: "horizon", title: title, unit: unit, plot: plot, style: .pkEnvelope,
                                          valueFormat: { GooseFormat.level($0) }, scrubReading: .linear)
        return CompositePlotSpec(domain: domain, lanes: [lane],
                                 markers: markers, axisFormat: .calendarDays, timeZone: timeZone,
                                 spoken: "\(title): \(eval.plannedDoses.count) planned doses",
                                 action: CoreAction("horizon.scrub", "Scrub \(title)"))
    }
}

extension AdherenceCalendarSnapshot {
    /// A one-day calendar, so a single day can be decoded by the grid's own rule.
    static func single(_ day: AdherenceDaySnapshot) -> AdherenceCalendarSnapshot {
        var calendar = AdherenceCalendarSnapshot.empty(fromDayIso: day.dayIso, toDayIso: day.dayIso)
        calendar.days = [day]
        return calendar
    }
}

private extension DoseUnit {
    func sameFamily(as other: DoseUnit) -> DoseUnit? { family == other.family ? self : nil }
}

// MARK: - A day of Doses

/// The core's levels, each in the unit its compound is dosed in: over one day, or over several that end with it.
struct JournalLevels: Sendable {
    struct Level: Identifiable, Sendable {
        let id: String
        let curve: GooseLevelCurve
        /// What may be left at bed, in the same unit. Only some compounds have one.
        let limit: Double?
        /// The compound's place in the palette, and its share of its own peak at the moment the page is about.
        let choice: GooseLevelChoice.Curve

        /// A line of it is drawn. A level that stays on the base line has none, so it is no curve of this day.
        var isOnPlot: Bool { GooseLevelMath.shares(curve.points, top: curve.top).contains { $0.share != nil } }
    }

    /// The compounds with a curve, in the core's order.
    let all: [Level]
    let start: Int64
    let end: Int64

    subscript(id: String) -> Level? { all.first { $0.id == JournalPage.canonical(id) } }

    /// The level at a moment, as every row writes it. Nothing outside the span.
    func shown(_ id: String, at moment: Int64) -> GooseReadout? {
        self[id].flatMap { level in GooseLevelMath.level(level.curve.points, at: moment).map(level.curve.measure.readout) }
    }

    /// The day of `bundle`, from the stream that Today's dial reads.
    init(_ bundle: GooseSnapshotBundle) {
        let today = bundle.today, start = today.streamWindowStartEpochSec, end = max(today.streamWindowEndEpochSec, start + 1)
        let customs = bundle.inputs.today.customCompounds
        self.start = start
        self.end = end
        all = today.channels.compactMap { channel in
            let id = JournalPage.canonical(channel.compoundId), levels = channel.rawCanonicalSamples.values
            guard levels.count > 1, let (measure, factor) = JournalPage.measure(id, solvedIn: channel.displayUnitLabel, in: bundle) else { return nil }
            let moments = GoosePkSampling.sampleEpochs(start: start, span: end - start, count: levels.count)
            return Level(
                id: id,
                curve: GooseLevelCurve(
                    mark: RecoveryBoard.mark(id, bundle), name: GooseSnapshotStore.compoundName(id, customs: customs), measure: measure,
                    points: zip(moments, levels).map { GooseLevelPoint(at: $0, level: $1.isFinite ? Double($1) * factor : nil) },
                    peak: channel.peakInHistoryCanonical * factor),
                limit: Self.limit(id, in: bundle).map { $0 * factor },
                choice: GooseLevelChoice.Curve(compoundId: id, slot: channel.slot, samples: channel.samples, windowStart: start, windowEnd: end,
                                               moment: bundle.isPastDay ? nil : today.nowEpochSec))
        }
    }

    /// `days` days that end with the day of `bundle`. The core gives 72 levels for a span, and 90 days need more for a compound that is
    /// gone in a night, so it is asked for a few days at a time.
    /// `ahead` more days follow it.
    init(_ bundle: GooseSnapshotBundle, days: Int, ahead: Int = 0, doses: [GooseDoseRecord]? = nil, only: String? = nil) throws {
        let zone = bundle.inputs.today.zone.pkZone
        guard let last = PkLocalDate(iso: bundle.today.dayIso) else { throw GooseStoreError.readFailed("") }
        let first = last.plusDays(-Int64(max(1, days) - 1))
        try self.init(bundle, from: DoseDueSlots.logicalDayWindow(first, zone: zone).start, to: DoseDueSlots.logicalDayWindow(last.plusDays(Int64(ahead)), zone: zone).end,
                      doses: doses, only: only)
    }

    init(_ bundle: GooseSnapshotBundle, from start: Int64, to end: Int64, doses: [GooseDoseRecord]? = nil, only: String? = nil) throws {
        var inputs = bundle.inputs.substances
        if let doses { inputs.doses = doses }
        let ids = only.map { [$0] } ?? bundle.today.channels.map(\.compoundId)
        // Never finer than 20 minutes and never more than 60 parts.
        let part = max(86_400, (end - start + 59) / 60)
        var points: [String: [GooseLevelPoint]] = [:], slots: [String: Int] = [:]
        var measures: [String: (measure: GooseLevelMeasure, factor: Double)] = [:]
        var from = start
        while from < end {
            try Task.checkCancellation()
            let to = min(end, from + part)
            let overlay = try PkOverlaySnapshot.build(inputs, startEpochSec: from, endEpochSec: to, compoundIds: ids)
            for raw in ids {
                let id = JournalPage.canonical(raw), lane = overlay.lanes.first { JournalPage.canonical($0.compoundId) == id }
                if let lane, measures[id] == nil {
                    measures[id] = JournalPage.measure(id, solvedIn: lane.displayUnitLabel, in: bundle)
                    slots[id] = lane.slot
                }
                // A part without a lane is one where nothing of it was left.
                let factor = measures[id]?.factor ?? 0
                points[id, default: []] += zip(overlay.epochsSec, lane?.percentOfPeak ?? overlay.epochsSec.map { _ in 0 }).map {
                    GooseLevelPoint(at: $0, level: $1 / 100 * (lane?.peakCanonical ?? 0) * factor)
                }
            }
            from = to
        }
        self.start = start
        self.end = end
        let customs = bundle.inputs.today.customCompounds
        all = ids.map(JournalPage.canonical).compactMap { id in
            guard let (measure, factor) = measures[id], let levels = points[id] else { return nil }
            // Two parts meet in one moment.
            var last: Int64?
            let line = levels.filter { point in
                defer { last = point.at }
                return point.at != last
            }
            return Level(id: id, curve: GooseLevelCurve(mark: RecoveryBoard.mark(id, bundle), name: GooseSnapshotStore.compoundName(id, customs: customs), measure: measure, points: line),
                         limit: Self.limit(id, in: bundle).map { $0 * factor },
                         choice: GooseLevelChoice.Curve(compoundId: id, slot: slots[id] ?? 0, share: 0))
        }
    }

    /// What the core says may be left at bed, in the unit it solves in.
    static func limit(_ id: String, in bundle: GooseSnapshotBundle) -> Double? {
        bundle.compounds.spec(id).flatMap { $0.clearanceThresholdCanonical ?? $0.bedtimeCautionCanonicalMg }
    }
}

/// The figure over the plot.
struct JournalFigure {
    let label: String
    let shown: GooseShown
    /// `Above 50 mg`. Only for a compound with a limit that is over it.
    var status: String?
    var supporting: GooseSupporting?
}

/// One compound on board, with its strip.
struct JournalLane: Identifiable {
    let id: String
    let name: String
    let mark: GooseMark
    let shown: GooseShown
    let detail: String?
    let level: JournalLevels.Level?
}

/// What the plot of Doses draws and what stands under it.
struct JournalPlot {
    let curves: [GooseLevelCurve]
    /// The names it leaves out.
    let others: [String]
    let ownUnit: Bool
}

/// Doses of one day, as the core has them. The words are the formatter's. A page puts them in their places.
struct JournalDoses {
    /// How many lanes stand before "Show 6 more".
    static let first = 8

    let bundle: GooseSnapshotBundle
    let levels: JournalLevels
    /// The user's choice in "In the plot". Nothing for a compound that has no curve on this day.
    let chosen: JournalLevels.Level?
    /// The compound the figure is about.
    let figureId: String?
    private let choice: GooseLevelChoice

    var isToday: Bool { !bundle.isPastDay }
    var zone: PkZone { bundle.inputs.today.zone.pkZone }
    var bed: Int64 { bundle.today.bedtimeEpochSec }
    /// Nobody set a bedtime, and too few nights are known for a usual one. The page then says "at 23:00", and no plot has a beam for bed.
    var isBedAssumed: Bool { bundle.bedtimeAssumed != nil }
    var bedBeam: Int64? { isBedAssumed ? nil : bed }
    /// When the day was read, so that a beam and the numbers beside it agree.
    var now: Int64 { bundle.today.nowEpochSec }
    var day: PkLocalDate { PkLocalDate(iso: bundle.today.dayIso) ?? DoseDueSlots.logicalDay(nowSec: now, zone: zone) }
    private var customs: [PkCompoundSpec] { bundle.inputs.today.customCompounds }
    private func compoundName(_ id: String) -> String { GooseSnapshotStore.compoundName(id, customs: customs) }

    init(_ bundle: GooseSnapshotBundle, chosen: String?) {
        self.bundle = bundle
        let levels = JournalLevels(bundle), bed = bundle.today.bedtimeEpochSec
        self.levels = levels
        self.chosen = chosen.flatMap { levels[$0] }
        // By itself it is the one with the largest share of its limit at bed, as on Today's dial.
        func shareAtBed(_ level: JournalLevels.Level) -> Double {
            guard let limit = level.limit, limit > 0 else { return 0 }
            return (GooseLevelMath.level(level.curve.points, at: bed) ?? 0) / limit
        }
        let limited = levels.all.filter { $0.limit != nil && GooseLevelMath.highest($0.curve.points) > 0 }.max { shareAtBed($0) < shareAtBed($1) }
        choice = GooseLevelChoice(levels.all.filter(\.isOnPlot).map(\.choice), figure: limited?.id ?? PkCompoundCatalog.caffeine.id)
        figureId = self.chosen?.id ?? limited?.id ?? choice.drawn.first?.compoundId
    }

    // MARK: The figure

    /// A compound with a limit, and one the user chose, stands there with what is left at bed. Any other with its level now.
    var figure: JournalFigure {
        guard let id = figureId, let level = levels[id] else {
            return JournalFigure(label: bedTitle(), shown: .missing(.notLogged))
        }
        let name = level.curve.name
        let atBedLevel = id == PkCompoundCatalog.caffeine.id ? bundle.today.caffeine.atBedtimeMg : GooseLevelMath.level(level.curve.points, at: bed)
        let atBed = shown(atBedLevel.map(level.curve.measure.readout))
        let status = level.limit.flatMap { limit in
            (atBedLevel ?? 0) > limit ? GooseFormatter.againstLimit(level.curve.measure.amount(limit), isAbove: true) : nil
        }
        let peak = GooseLevelMath.marked(level.curve.points, now: nil).map { (at: $0.at, shown: level.curve.measure.readout($0.level)) }
        guard isToday else {
            return JournalFigure(label: bedTitle(name), shown: atBed, status: status,
                                 supporting: peak.map { .reading(label: "Peak", shown: .value($0.shown), line: GooseFormatter.at($0.at, zone: zone)) })
        }
        let rightNow = shown(onBoard[id].map { JournalPage.levelReadout($0, in: bundle) } ?? levels.shown(id, at: now))
        let peakLine = peak.map { GooseFormatter.peakAt($0.shown, moment: $0.at, zone: zone) }
        if chosen == nil, level.limit == nil {
            return JournalFigure(label: GooseFormatter.levelTitle(now, atBed: false, zone: zone, compound: name), shown: rightNow,
                                 supporting: .reading(label: bedTitle(), shown: atBed, line: peakLine))
        }
        return JournalFigure(label: bedTitle(name), shown: atBed, status: status,
                             supporting: .reading(label: GooseFormatter.nowAt(now, zone: zone), shown: rightNow, line: peakLine))
    }

    private func bedTitle(_ compound: String? = nil) -> String {
        isBedAssumed ? GooseFormatter.levelTitleAt(bed, zone: zone, compound: compound)
            : GooseFormatter.levelTitle(bed, atBed: true, zone: zone, compound: compound)
    }

    /// `Assumes 75 kg`, under a level of alcohol.
    var weightAssumed: String? {
        guard let id = figureId, case .bloodAlcohol? = levels[id]?.curve.measure else { return nil }
        return bundle.weightAssumed
    }

    private func shown(_ readout: GooseReadout?) -> GooseShown { readout.map { GooseShown.value($0).withReason() } ?? .missing(.notLoaded) }

    // MARK: The plot

    /// Every compound that a plot could draw, the drawn ones first.
    var inPlot: [JournalLevels.Level] { (choice.drawn + choice.notDrawn).compactMap { levels[$0.compoundId] } }
    var drawnCount: Int { choice.drawn.count }

    /// The curves of `span`, which is the day's own or several days that end with it: the same compounds in the same order, whatever the span.
    /// Under it stand only the names that have a lane on the page: what was gone by then is in no list there.
    func plot(_ span: JournalLevels, atBed: GooseOnBoard? = nil) -> JournalPlot {
        if let chosen { return JournalPlot(curves: [span[chosen.id]?.curve].compactMap { $0 }, others: [], ownUnit: true) }
        let curves = choice.drawn.compactMap { span[$0.compoundId]?.curve }
        let listed: Set<String>? = isToday ? Set(onBoard.keys) : atBed.map { Set($0.compoundIds.map(JournalPage.canonical)) }
        let others = choice.notDrawn.map(\.compoundId).filter { listed?.contains($0) ?? true }
        return JournalPlot(curves: curves, others: others.map(compoundName), ownUnit: curves.count == 1 && others.isEmpty)
    }

    /// Why the plot of the page itself leaves this one out.
    func whyNotDrawn(_ level: JournalLevels.Level) -> String? {
        guard choice.notDrawn.contains(where: { $0.compoundId == level.id }) else { return nil }
        let colours = GooseColorRoles.dark.compoundPalette.count
        if let other = choice.drawn.first(where: { ($0.slot - level.choice.slot) % colours == 0 }) {
            return GooseFormatter.hasItsColour(compoundName(other.compoundId))
        }
        return "Four are drawn"
    }

    // MARK: On board

    private var onBoard: [String: SubstancesSnapshot.OnBoard] {
        Dictionary(bundle.substances.onBoard.map { (JournalPage.canonical($0.compoundId), $0) }, uniquingKeysWith: { one, _ in one })
    }

    /// The ids in the order of the lanes: those of the plot first, then the rest.
    private func inOrder(_ ids: [String]) -> [String] {
        let place = Dictionary((choice.drawn + choice.notDrawn).enumerated().map { ($0.element.compoundId, $0.offset) }, uniquingKeysWith: min)
        return ids.sorted { (place[$0] ?? .max, $0) < (place[$1] ?? .max, $1) }
    }

    /// What is on board now. On a day that is over, what was at bed: `atBed` is the core's answer for that moment.
    func lanes(atBed: GooseOnBoard?) -> [JournalLane] {
        if isToday {
            let items = onBoard
            return inOrder(Array(items.keys)).compactMap { id in
                items[id].map { lane(id, shown: shown(JournalPage.levelReadout($0, in: bundle)), leftOut: $0.dosesLeftOut, below: $0.clearBelowEpochSec, halfLife: $0.halfLifeHours) }
            }
        }
        return inOrder((atBed?.compoundIds ?? []).map(JournalPage.canonical)).map { id in
            lane(id, shown: levels.shown(id, at: bed).map { .value($0) } ?? .missing(.noCurve), leftOut: atBed?.dosesLeftOut[id], below: nil,
                 halfLife: bundle.compounds.spec(id)?.halfLifeHours)
        }
    }

    private func lane(_ id: String, shown: GooseShown, leftOut: DosesLeftOut?, below: Int64?, halfLife: Double?) -> JournalLane {
        let level = levels[id], last = JournalPage.allDoses(bundle).filter { JournalPage.canonical($0.compoundId) == id && $0.takenAtEpochSec <= now }
            .max { $0.takenAtEpochSec < $1.takenAtEpochSec }
        let lastDay = last?.logicalDay(or: zone), isAhead = below.map { $0 > now } ?? false
        // A level that some doses are missing from says so before anything else.
        let detail = leftOut?.text ?? GooseFormatter.onBoardRow(
            route: last?.route, halfLifeHours: halfLife, below: isAhead ? level.flatMap { level in level.limit.map(level.curve.measure.amount) } : nil,
            belowAt: isAhead ? below : nil, lastDose: lastDay == day ? nil : lastDay, zone: zone, today: day)
        return JournalLane(id: id, name: compoundName(id), mark: RecoveryBoard.mark(id, bundle), shown: shown, detail: detail, level: level)
    }

    /// The compounds that are almost gone, in one line.
    func almostGone(atBed: GooseOnBoard?) -> String? {
        let ids = isToday ? bundle.onBoardAnswer.almostGoneIds : atBed?.almostGoneIds ?? []
        return GooseFormatter.almostGone(ids.map { compoundName(JournalPage.canonical($0)) })
    }

    // MARK: Taken

    /// The doses of the day, by the clock where each was taken, the latest first. Those of one moment go by name, the same on every phone.
    var taken: [GooseDoseRecord] {
        func name(_ dose: GooseDoseRecord) -> String { compoundName(JournalPage.canonical(dose.compoundId)) }
        return JournalPage.allDoses(bundle).filter { $0.takenAtEpochSec <= now && $0.logicalDay(or: zone) == day }
            .sorted { ($1.takenAtEpochSec, name($0), $0.id) < ($0.takenAtEpochSec, name($1), $1.id) }
    }

    /// The last dose there is, for "Log 120 mg Caffeine again". One that a meal gave, carries no recorded route, or holds a worded unit Quick Log cannot repeat is not repeated blindly.
    var last: GooseDoseRecord? {
        JournalPage.allDoses(bundle).filter {
            $0.takenAtEpochSec <= now && $0.unreadable != true && $0.route != nil && $0.journalQuantity == nil && !JournalPage.isOfAMeal($0)
        }
        .max { ($0.takenAtEpochSec, $0.id) < ($1.takenAtEpochSec, $1.id) }
    }

    /// The first dose that is due by `moment`, for a card that is about something else.
    static func alsoDue(_ bundle: GooseSnapshotBundle?, by moment: Int64) -> String? {
        guard let bundle else { return nil }
        let slots = Dictionary(bundle.today.dueCheckIns.map { ($0.slotKey, $0) }, uniquingKeysWith: { one, _ in one })
        let due = bundle.today.dueGroups.flatMap(\.items).compactMap { item in slots[item.slotKey].map { (item: item, at: $0.scheduledEpochSec) } }
            .filter { $0.at <= moment }.min { $0.at < $1.at }
        return due.map { GooseFormatter.alsoDue(GooseFormatter.amount($0.item.amount, unit: $0.item.unit), compound: $0.item.compoundName, since: $0.at,
                                                zone: bundle.inputs.today.zone.pkZone) }
    }
}

extension JournalPage {
    /// The amount of a dose as it was typed, or that it was not recorded.
    static func amount(_ dose: GooseDoseRecord) -> GooseReadout {
        if dose.unreadable != true, let words = dose.journalQuantity { return words.readout }
        return GooseFormatter.amount(dose.doseUnknown == true ? nil : dose.amount, unit: dose.unit)
    }

    /// A dose that was worked out from a meal: it names something, and no slot of a program (`CompoundHabit`). It goes and comes back
    /// with that meal.
    static func isOfAMeal(_ dose: GooseDoseRecord) -> Bool { dose.externalRefId.map { !$0.hasPrefix("sched:") } ?? false }
}

extension GooseLevelMeasure {
    /// A limit, which is an amount and no level, so it has no `est.`
    func amount(_ number: Double) -> GooseReadout {
        switch self {
        case .dose(let unit): GooseFormatter.amount(number, unit: unit)
        case .bloodAlcohol: GooseFormatter.bloodAlcohol(number, estimated: false)
        }
    }
}

/// The next dose of a running program.
struct JournalComing: Identifiable, Sendable {
    /// The slot of the first dose in it.
    let id: String
    /// The program's name, or its compound's where the two are one.
    let title: String
    /// Only for a dose that stands under its compound's own name.
    let compoundId: String?
    let at: Int64
    let amounts: [GooseReadout]
    let programId: String?
    /// Its slot, for one dose that can be taken today already.
    let slot: GooseDueCheckIn?

    /// One amount, or how many doses.
    var shown: GooseReadout { amounts.count == 1 ? amounts[0] : GooseFormatter.doses(amounts.count) }
}

/// What Doses shows of its day that the day's bundle does not carry. Each has its own answer: a read that failed did not find nothing.
struct JournalReads: Sendable {
    /// The day these are of. Another day's never stand.
    var dayIso = ""
    /// What became of every dose that was due that day.
    var slots = RecoveryRead<[DaySlot]>.loading
    var atBed = RecoveryRead<GooseOnBoard>.loading
    var bloodMarkers = RecoveryRead<Int>.loading
    /// The soonest first.
    var comingUp: [JournalComing]?
    var programsRunning: Int?

    /// `now` is the present, also on a past day.
    @MainActor
    static func read(_ model: GooseAppModel, _ bundle: GooseSnapshotBundle, now: Int64) async -> JournalReads {
        let dayIso = bundle.today.dayIso
        var out = JournalReads(dayIso: dayIso)
        let plans = await Task.detached { (comingUp(bundle, now: now), running(bundle, now: now)) }.value
        (out.comingUp, out.programsRunning) = plans
        if bundle.isPastDay { out.atBed = await Task.detached { atBed(bundle.inputs.today, moment: bundle.today.bedtimeEpochSec) }.value }
        // A golden fixture has no store, so its own rows are all there is.
        guard !model.isFixtureLaunch else {
            out.slots = .done(await Task.detached { slots(of: bundle, now: now) }.value)
            out.bloodMarkers = .done(0)
            return out
        }
        let zone = bundle.inputs.today.zone.pkZone
        do {
            out.slots = .done(try await model.readJournal { journal in
                guard let day = PkLocalDate(iso: dayIso) else { return [] }
                let schedules = try await journal.listSchedules()
                let doses = try await journal.slotDoses(schedules, from: day, to: day, nowSec: now, zone: zone)
                let skipped = DoseDueSlots.skippedSlotKeys(try await journal.listFoodSuppressions(), schedules: schedules, zone: zone)
                return DoseDueSlots.days(from: day, to: day, nowSec: now, zone: zone, schedules: schedules,
                                         doses: doses.map(DoseDueSlots.DoseEvidence.init), skippedSlotKeys: skipped)
            })
        } catch { out.slots = .notLoaded }
        do { out.bloodMarkers = .done(try await model.readJournal { try await $0.listBiomarkerPanels().count }) } catch { out.bloodMarkers = .notLoaded }
        return out
    }

    private static func slots(of bundle: GooseSnapshotBundle, now: Int64) -> [DaySlot] {
        guard let day = PkLocalDate(iso: bundle.today.dayIso) else { return [] }
        return DoseDueSlots.days(from: day, to: day, nowSec: now, zone: bundle.inputs.today.zone.pkZone,
                                 schedules: bundle.inputs.today.schedules.compactMap { try? $0.schedule() }, doses: GooseSlotContext(bundle).doses,
                                 skippedSlotKeys: bundle.inputs.dismissedSlotKeys)
    }

    private static func atBed(_ input: TodayInputs, moment: Int64) -> RecoveryRead<GooseOnBoard> {
        do {
            let overrides = try input.compoundOverrides.map {
                try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
            }
            return .done(try GooseOnBoard.at(moment, doses: input.doses.map { try $0.pkInput() }, meals: input.mealEpochsSec, zone: input.zone.pkZone,
                                             customCompounds: input.customCompounds, compoundOverrides: overrides, bodyContext: input.bodyContext))
        } catch { return .notLoaded }
    }

    /// How many programs have started, are not paused and are not over.
    private static func running(_ bundle: GooseSnapshotBundle, now: Int64) -> Int {
        Set(bundle.inputs.today.schedules.filter { record in
            record.active != false && (record.endEpochSec.map { $0 > now } ?? true) && JournalPage.state(record, in: bundle) != nil
        }.map { $0.programId ?? $0.id }).count
    }

    /// The next dose of each running program, which is neither due nor taken early nor skipped, by the core's own list of a schedule's doses.
    /// Doses of one program that fall together are one row. A pause has no next dose.
    private static func comingUp(_ bundle: GooseSnapshotBundle, now: Int64) -> [JournalComing] {
        let zone = bundle.inputs.today.zone.pkZone, today = DoseDueSlots.logicalDay(nowSec: now, zone: zone)
        let context = GooseSlotContext(bundle), logged = context.doses.map(ScheduleDose.init)
        let next = bundle.inputs.today.schedules.compactMap { record -> (record: GooseScheduleRecord, time: SlotTime)? in
            guard record.active != false, let schedule = try? record.schedule() else { return nil }
            // A cycle can have weeks off, so it looks further only when it has to.
            for days: Int64 in [21, 400] {
                let times = DoseDueSlots.times(of: schedule, doses: logged, from: today, to: today.plusDays(days), zone: zone)
                if let time = times.first(where: { $0.atSec > now && context.standing(of: $0.key, takenAtSec: $0.atSec) == .open }) { return (record, time) }
            }
            return nil
        }
        return Dictionary(grouping: next) { $0.record.programId ?? $0.record.id }.values.compactMap { group -> JournalComing? in
            guard let at = group.map({ $0.time.atSec }).min() else { return nil }
            let doses = group.filter { $0.time.atSec == at }.sorted { $0.record.id < $1.record.id }
            guard let one = doses.first else { return nil }
            let customs = bundle.inputs.today.customCompounds
            let program = bundle.substances.programs.first { $0.id == one.record.programId }?.title
            let compound = GooseSnapshotStore.compoundName(one.record.compoundId, customs: customs), isItsCompounds = doses.count == 1 && (program ?? compound) == compound
            return JournalComing(
                id: one.time.key, title: isItsCompounds ? compound : program ?? doses.map { GooseSnapshotStore.compoundName($0.record.compoundId, customs: customs) }.joined(separator: ", "),
                compoundId: isItsCompounds ? JournalPage.canonical(one.record.compoundId) : nil, at: at,
                amounts: doses.map { GooseFormatter.amount($0.time.step.doseQuantity.amount, unit: $0.time.step.doseQuantity.unit) },
                programId: one.record.programId,
                slot: doses.count == 1 ? bundle.today.dueCheckIns.first { $0.slotKey == one.time.key } : nil)
        }.sorted { ($0.at, $0.title) < ($1.at, $1.title) }
    }
}

// MARK: - The one level formatter

extension GooseFormat {
    /// What `level` prints for a level too small to show at four decimals: never `0`, because it is not zero.
    static let belowPrintableLevel = "<0.0001"

    /// One PK level in its compound's own unit, as **both phones** print it (Android `JournalFormat.level`,
    /// `ui/journal/JournalModels.kt`). The rule, and the same expected strings, are pinned on both sides by one
    /// shared table (`JournalContractTests.theLevelFormatterPrintsTheSameStringsAsAndroid`, Android
    /// `JournalContractTest.theLevelFormatterPrintsTheSameStringsAsTheiPhone`).
    ///
    /// The owner's rule is that a measurement is never hidden, and the deck's old "one decimal under 10" rule hid
    /// every one it could not fit: an alcohol level of 0.016 g/dL printed `0.0` and lost its meter, on both phones
    /// and for every body. So:
    ///  - **10 and above**: no decimals (`41`), because a tenth of 41 mg is noise.
    ///  - **1 to under 10**: one decimal (`9.4`), the deck's long-standing look for a milligram.
    ///  - **above 0 and under 1**: enough decimals for **two significant figures**, at most four, trailing zeros
    ///    dropped (`0.5`, `0.96`, `0.016`) — so a BAC reads as a BAC instead of as nothing.
    ///  - **exactly 0**: `0`.
    ///  - **positive but under 0.00005**, which four decimals would round to zero: `belowPrintableLevel`, the one
    ///    string that says "smaller than this surface can print" without claiming the level is gone.
    ///
    /// `%.*f` rounds the **exact binary value** half to even, and Android's `JournalFormat.level` rounds the same way
    /// (`BigDecimal`), so a near-tie prints one string on both phones (`9.95` is `9.9`, `0.995` is `0.99`, `12.5` is
    /// `12`); the shared table pins ten of them.
    ///
    /// It lives here, beside the deck that needed it, rather than in `GooseScreenKit`'s `GooseFormat` declaration:
    /// this lane owns this file, and `Design/Field` and `Screens/Journal` both reach it either way.
    /// Exact IEEE-754 binary64 value rounded to `digits` (`0...4`) decimal places half-to-even, matching
    /// Android's `BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN)`. (`String(format: "%.*f", locale:)`
    /// on Apple platforms routes through decimal conversion and rounds near-ties like `0.295` up instead of down.)
    private static func binaryLevel(_ value: Double, digits: Int) -> String {
        let bits = value.bitPattern
        let expBits = Int((bits >> 52) & 0x7FF)
        let fracBits = bits & 0x000F_FFFF_FFFF_FFFF
        let significand: UInt64 = expBits == 0 ? fracBits : (UInt64(1) << 52) | fracBits
        let exponent = expBits == 0 ? -1074 : expBits - 1075

        let shift = exponent + digits
        if shift >= 0 {
            return exactBinaryInteger(significand, shift: shift)
        }

        let divisorBits = -shift
        let rounded: UInt64
        if divisorBits >= 64 {
            // `significand * 5^digits < 2^53 * 625 < 2^63 <= 2^(divisorBits - 1)`, so strictly below 0.5.
            rounded = 0
        } else {
            let pow5Table: [UInt64] = [1, 5, 25, 125, 625]
            let product = significand * pow5Table[digits]
            var q = product >> divisorBits
            let rem = product & ((UInt64(1) << divisorBits) - 1)
            let half = UInt64(1) << (divisorBits - 1)
            if rem > half || (rem == half && (q & 1) == 1) {
                q += 1
            }
            rounded = q
        }

        if digits == 0 { return String(rounded) }
        let pow10Table: [UInt64] = [1, 10, 100, 1_000, 10_000]
        let whole = rounded / pow10Table[digits]
        let frac = String(rounded % pow10Table[digits])
        return "\(whole)." + String(repeating: "0", count: digits - frac.count) + frac
    }

    private static func exactBinaryInteger(_ significand: UInt64, shift: Int) -> String {
        if shift <= 10 { return String(significand << shift) }
        let base: UInt64 = 1_000_000_000
        var chunks: [UInt32] = [UInt32(significand % base), UInt32(significand / base)]
        var remaining = shift
        while remaining > 0 {
            let step = min(remaining, 30)
            var carry: UInt64 = 0
            for i in chunks.indices {
                let v = (UInt64(chunks[i]) << step) + carry
                chunks[i] = UInt32(v % base)
                carry = v / base
            }
            while carry > 0 {
                chunks.append(UInt32(carry % base))
                carry /= base
            }
            remaining -= step
        }
        while chunks.count > 1 && chunks.last == 0 { chunks.removeLast() }
        var out = String(chunks[chunks.count - 1])
        for i in stride(from: chunks.count - 2, through: 0, by: -1) {
            let part = String(chunks[i])
            out += String(repeating: "0", count: 9 - part.count) + part
        }
        return out
    }

    static func level(_ value: Double) -> String {
        guard value.isFinite, value > 0 else { return "0" }
        if value >= 10 { return binaryLevel(value, digits: 0) }
        if value >= 1 { return binaryLevel(value, digits: 1) }
        // `floor(log10(v))` is the exponent of the first significant digit: 0.016 -> -2, so two figures need 3 places.
        let decimals = min(max(1 - Int(floor(log10(value))), 2), 4)
        var text = binaryLevel(value, digits: decimals)
        if text.contains(".") {
            while text.hasSuffix("0") { text.removeLast() }
            if text.hasSuffix(".") { text.removeLast() }
        }
        return JournalPage.printsZero(text) ? belowPrintableLevel : text
    }
}
