import Foundation

public enum HorizonDayKind: String, Codable, Sendable, CaseIterable {
    case onDay = "ON_DAY"
    case cycleOff = "CYCLE_OFF"
    case washout = "WASHOUT"
}

public struct PlannedHorizonDose: Sendable, Hashable {
    public let id: String
    public let scheduleId: String
    public let programId: String?
    public let compoundId: String
    public let dayIso: String
    public let epochSec: Int64
    public let stepIndex: Int
    public let stepLabel: String
    public let quantity: DoseQuantity
    public let route: Route
    public let formulation: Formulation
    public let isConfirmedMatch: Bool
    public let doseInput: PkDoseInput

    public init(id: String, scheduleId: String, programId: String?, compoundId: String, dayIso: String, epochSec: Int64,
                stepIndex: Int, stepLabel: String, quantity: DoseQuantity, route: Route, formulation: Formulation,
                isConfirmedMatch: Bool, doseInput: PkDoseInput) {
        self.id = id
        self.scheduleId = scheduleId
        self.programId = programId
        self.compoundId = compoundId
        self.dayIso = dayIso
        self.epochSec = epochSec
        self.stepIndex = stepIndex
        self.stepLabel = stepLabel
        self.quantity = quantity
        self.route = route
        self.formulation = formulation
        self.isConfirmedMatch = isConfirmedMatch
        self.doseInput = doseInput
    }
}

public struct HorizonCurvePoint: Sendable, Hashable {
    public let epochSec: Int64
    public let centralCanonical: Double
    public let totalCanonical: Double
    public let isProjected: Bool

    public init(epochSec: Int64, centralCanonical: Double, totalCanonical: Double, isProjected: Bool) {
        self.epochSec = epochSec
        self.centralCanonical = centralCanonical
        self.totalCanonical = totalCanonical
        self.isProjected = isProjected
    }
}

public struct HorizonDayBand: Sendable, Hashable {
    public let dayIso: String
    public let kind: HorizonDayKind
    public let stepIndex: Int?
    public let stepLabel: String?
    public let plannedDoseCanonical: Double
    /// Nil on a day whose level nobody can give (`PkHorizonEvaluation.points`).
    public let peakCanonical: Double?
    public let troughCanonical: Double?

    public init(dayIso: String, kind: HorizonDayKind, stepIndex: Int?, stepLabel: String?,
                plannedDoseCanonical: Double, peakCanonical: Double?, troughCanonical: Double?) {
        self.dayIso = dayIso
        self.kind = kind
        self.stepIndex = stepIndex
        self.stepLabel = stepLabel
        self.plannedDoseCanonical = plannedDoseCanonical
        self.peakCanonical = peakCanonical
        self.troughCanonical = troughCanonical
    }
}

public struct PkHorizonEvaluation: Sendable, Hashable {
    public let compoundId: String
    /// The unit every level here is in: mg, mL or IU, whatever unit the compound is dosed in.
    public let displayUnit: DoseUnit
    public let startEpochSec: Int64
    public let endEpochSec: Int64
    public let asOfEpochSec: Int64
    public let plannedDoses: [PlannedHorizonDose]
    /// The level of the doses that can be used and of the planned ones. Up to now there is none when doses were taken and not one of
    /// them can be used: that level is not known, and it is not 0.
    public let points: [HorizonCurvePoint]
    public let days: [HorizonDayBand]
    public let overallPeakCanonical: Double
    public let overallTroughCanonical: Double
    /// The doses taken that are in no level here. They count as taken all the same, for the days and for the steps.
    public let dosesLeftOut: DosesLeftOut?

    public init(compoundId: String, displayUnit: DoseUnit, startEpochSec: Int64, endEpochSec: Int64,
                asOfEpochSec: Int64, plannedDoses: [PlannedHorizonDose], points: [HorizonCurvePoint],
                days: [HorizonDayBand], overallPeakCanonical: Double, overallTroughCanonical: Double,
                dosesLeftOut: DosesLeftOut? = nil) {
        self.compoundId = compoundId
        self.displayUnit = displayUnit
        self.startEpochSec = startEpochSec
        self.endEpochSec = endEpochSec
        self.asOfEpochSec = asOfEpochSec
        self.plannedDoses = plannedDoses
        self.points = points
        self.days = days
        self.overallPeakCanonical = overallPeakCanonical
        self.overallTroughCanonical = overallTroughCanonical
        self.dosesLeftOut = dosesLeftOut
    }
}

/// DST-safe civil-time schedule expansion supporting `cycle_on_days / cycle_off_days`, finite `endEpochSec`,
/// washout step suppression, and `ACTUAL_DOSE_ALIGNED` date shifting for weekly/multi-day protocols. `ScheduleProgress` says
/// which step each day is in.
public enum PkHorizonEngine {
    static let daySeconds: Int64 = 86_400

    /// A step interval as whole civil days, at least one. An unvalidated interval past any horizon saturates (about
    /// 10,000 years) instead of trapping in the `Int64` conversion, so the walk simply stops after the dose it has.
    static func intervalDays(_ hours: Double) -> Int64 {
        let days = (hours / 24.0).rounded()
        return days.isFinite ? Int64(max(1, min(days, 3_650_000))) : 3_650_000
    }

    /// The biological day (04:00 to 04:00) a dose at `localSec` on calendar date `date` belongs to. Cycles and the
    /// adherence calendar count these days, as `DoseDueSlots.slots` does.
    static func biologicalDay(_ date: PkLocalDate, localSec: Int64) -> PkLocalDate {
        localSec < DoseDueSlots.rolloverHour * 3_600 ? date.plusDays(-1) : date
    }

    /// The day of a schedule's first dose: its own (`DoseSchedule.startDayIso`), else the one its start instant is read as here. The
    /// second is for one that is being made and is not saved yet. The store gives every schedule it reads its own day.
    static func firstDay(of schedule: DoseSchedule, zone: PkZone) -> PkLocalDate {
        schedule.startDayIso.flatMap(PkLocalDate.init(iso:)) ?? firstDay(byStartOf: schedule, zone: zone)
    }

    /// The day of its last dose or the last day it can have one, nil when it has no end. The end is kept as a moment, the last second of its
    /// days or the one after it, by the clock of the place where it was made. Read on another clock that moment can be before the last
    /// dose. So its days are counted from the start, as many as it was made for, and they begin on its first day.
    ///
    /// When nobody knows where it was made and its dose has a time of its own, its first day can be one off here, and the last one with it.
    /// The end was a midnight there, and that is less than 12 hours from the same one here: the last day is the one before the midnight
    /// that the end is nearest to. Not when the first dose is at the start itself. Then the doses are the same moments here as there, and
    /// one more would be a dose after the end. An end that is a whole number of days after the start is no midnight.
    public static func lastDay(of schedule: DoseSchedule, zone: PkZone) -> PkLocalDate? {
        schedule.endEpochSec.map { end in
            let length = end - schedule.startEpochSec, first = firstDay(of: schedule, zone: zone)
            let counted = first.plusDays(max(1, PkLocalDate.floorDiv(length + daySeconds - 1, daySeconds)) - 1)
            guard !schedule.isFirstDayKnown, let step = BiohackJsonCodec.sortedSteps(schedule.steps).first,
                  ![0, daySeconds - 1].contains(PkLocalDate.floorMod(length, daySeconds)) else { return counted }
            let dose = DoseDueSlots.instant(ofLocalSecond: DoseDueSlots.timeOfDay(schedule, step, zone: zone), onDay: first, zone: zone)
            guard dose != schedule.startEpochSec else { return counted }
            let nearest = PkLocalDate(epochDay: PkLocalDate.floorDiv(zone.localSeconds(atEpoch: end) + daySeconds / 2, daySeconds) - 1)
            return min(max(nearest, counted.plusDays(-1)), counted.plusDays(1))
        }
    }

    /// The first day by the start instant alone, for a schedule that is made now: the date it starts on, or the biological day
    /// before it when the first dose is taken between midnight and 04:00 on that date. A daily dose whose time was over when the
    /// schedule started has its first one the next day.
    static func firstDay(byStartOf schedule: DoseSchedule, zone: PkZone) -> PkLocalDate {
        let date = PkLocalDate(epochSec: schedule.startEpochSec, zone: zone)
        let startSec = PkLocalDate.floorMod(zone.localSeconds(atEpoch: schedule.startEpochSec), daySeconds)
        let first = BiohackJsonCodec.sortedSteps(schedule.steps).first
        let doseSec = first?.targetLocalMin.map { Int64($0) * 60 } ?? startSec
        let day = doseSec >= startSec ? biologicalDay(date, localSec: doseSec) : date
        func sinceRollover(_ second: Int64) -> Int64 { PkLocalDate.floorMod(second - DoseDueSlots.rolloverHour * 3_600, daySeconds) }
        let isOver = day == biologicalDay(date, localSec: startSec) && sinceRollover(doseSec) < sinceRollover(startSec)
        return isOver && (first?.intervalHours ?? 24) <= 24 ? day.plusDays(1) : day
    }

    /// The days that the builds before 23 December 2026 gave a schedule, which kept neither of them. The user has lived by them,
    /// so the store reads such a schedule with them, and writes them down once (`SqliteBiohackStore.withItsDays`).
    ///
    /// Those builds put a daily dose of day D at its time on the date D, also one between midnight and 04:00, and offered it from
    /// the start instant on. Doses with more than a day between them they counted from the start itself, so for those the night
    /// belongs to the evening before, as it does now. Day one of an on/off cycle, when the form gave none, was the date of the
    /// start, also when that day's dose was over already.
    static func daysFromBefore(_ schedule: DoseSchedule, zone: PkZone) -> (first: PkLocalDate, cycle: PkLocalDate) {
        let step = BiohackJsonCodec.sortedSteps(schedule.steps).first
        if let step, step.intervalHours > 24 {
            let first = firstDay(byStartOf: schedule, zone: zone)
            return (first, first)
        }
        let date = PkLocalDate(epochSec: schedule.startEpochSec, zone: zone)
        let startSec = PkLocalDate.floorMod(zone.localSeconds(atEpoch: schedule.startEpochSec), daySeconds)
        let isOver = (step?.targetLocalMin).map { Int64($0) * 60 < startSec } ?? false
        return (isOver ? date.plusDays(1) : date, date)
    }

    /// Day one of an on/off cycle.
    static func cycleAnchor(of schedule: DoseSchedule, zone: PkZone) -> PkLocalDate {
        schedule.cycleAnchorDayIso.flatMap(PkLocalDate.init(iso:)) ?? firstDay(of: schedule, zone: zone)
    }

    static func isCycleOnDay(schedule: DoseSchedule, day: PkLocalDate, zone: PkZone) -> Bool {
        guard let on = schedule.cycleOnDays, on > 0 else { return true }
        let off = max(0, schedule.cycleOffDays ?? 0)
        if off == 0 { return true }
        let delta = day.epochDay - cycleAnchor(of: schedule, zone: zone).epochDay
        if delta < 0 { return false }
        let period = Int64(on + off)
        return PkLocalDate.floorMod(delta, period) < Int64(on)
    }

    static func dayKind(schedule: DoseSchedule, step: TitrationStep?, day: PkLocalDate, zone: PkZone) -> HorizonDayKind {
        if step?.stepKind == .washout { return .washout }
        return isCycleOnDay(schedule: schedule, day: day, zone: zone) ? .onDay : .cycleOff
    }

    /// Generates DST-safe planned doses over `(afterEpochSec, untilEpochSec]` in `zone`. `confirmedDoses` are the logged doses;
    /// those up to `afterEpochSec` decide the step a titration is in, and every later dose is supposed to be taken.
    static func generatePlannedDoses(schedule: DoseSchedule, confirmedDoses: [PkDoseInput] = [],
                                            afterEpochSec: Int64, untilEpochSec: Int64,
                                            zone: PkZone) throws -> [PlannedHorizonDose] {
        try plan(schedule: schedule, doses: confirmedDoses.map(ScheduleDose.init), afterEpochSec: afterEpochSec,
                 untilEpochSec: untilEpochSec, asOfEpochSec: afterEpochSec, zone: zone).planned
    }

    /// The planned doses over `(afterEpochSec, untilEpochSec]`, and the schedule's steps across them. Up to `asOfEpochSec` a
    /// titration's step comes from the doses that were logged. After it, each planned dose is supposed to be taken. The days are
    /// those of `DoseDueSlots.times`, so a late dose moves none of them. A dose that was taken before its time, or was skipped, is not
    /// planned again (`DoseDueSlots.settledAhead`). `running` are the other schedules that run, whose doses are not this one's.
    static func plan(schedule: DoseSchedule, running: [DoseSchedule] = [], doses: [ScheduleDose], skippedSlotKeys: Set<String> = [],
                     afterEpochSec: Int64, untilEpochSec: Int64, asOfEpochSec: Int64,
                     zone: PkZone) throws -> (planned: [PlannedHorizonDose], progress: ScheduleProgress) {
        let logged = doses.filter { $0.takenAtEpochSec <= asOfEpochSec }
        let progress = ScheduleProgress(schedule: schedule, doses: logged, zone: zone)
        if !schedule.active || schedule.steps.isEmpty || untilEpochSec < afterEpochSec { return ([], progress) }
        let settled = DoseDueSlots.settledAhead(nowSec: asOfEpochSec, zone: zone, schedules: running.filter { $0.id != schedule.id } + [schedule],
                                                doses: logged.map(DoseDueSlots.DoseEvidence.init), skippedSlotKeys: skippedSlotKeys)

        var planned: [PlannedHorizonDose] = []
        func emit(_ step: TitrationStep, on day: PkLocalDate, epochSec: Int64) throws {
            let route = step.route ?? schedule.route
            let formulation = step.formulation ?? schedule.formulation
            let input = try PkDoseInput(
                id: "projected_\(schedule.id)_\(planned.count + 1)", compoundId: schedule.compoundId,
                quantity: step.doseQuantity, takenAtEpochSec: epochSec, route: route,
                formulation: formulation, fedState: .fasted, doseUnknown: false,
                scheduleId: schedule.id, utcOffsetSeconds: zone.offsetSec(atEpoch: epochSec))
            planned.append(PlannedHorizonDose(
                id: input.id, scheduleId: schedule.id, programId: schedule.programId,
                compoundId: schedule.compoundId, dayIso: day.description, epochSec: epochSec,
                stepIndex: step.stepIndex, stepLabel: step.shownLabel,
                quantity: step.doseQuantity, route: route, formulation: formulation, isConfirmedMatch: false, doseInput: input))
        }

        var walk = SlotWalk(progress, from: DoseDueSlots.logicalDay(nowSec: min(afterEpochSec, asOfEpochSec), zone: zone))
        let lastDay = DoseDueSlots.logicalDay(nowSec: untilEpochSec, zone: zone)
        while let slot = walk.next(through: lastDay) {
            // The curve has every dose of a day that has several. The due list has one for each day.
            let interval = slot.step.intervalHours < 24 ? (slot.step.intervalHours * 3_600.0).kotlinRoundToLong.coerceAtLeast(60) : daySeconds
            let dayEnd = DoseDueSlots.logicalDayWindow(slot.day, zone: zone).end
            let times = (0..<max(1, daySeconds / interval)).map { slot.atSec + $0 * interval }.filter { $0 == slot.atSec || $0 < dayEnd }
            let isBehind = settled.taken.contains(slot.key) || settled.skipped.contains(slot.key)
            for at in times where at > afterEpochSec && at <= untilEpochSec && !(isBehind && at == slot.atSec) { try emit(slot.step, on: slot.day, epochSec: at) }
            // A dose taken early is counted among the logged ones, and a skipped one is no dose of its step.
            if !isBehind, times.contains(where: { $0 > asOfEpochSec }) { walk.take(slot) }
        }
        return (planned, walk.progress)
    }

    /// Evaluates continuous solid-actual + dashed-projected exposure curve and daily Peak/Trough summaries
    /// over `[startEpochSec, endEpochSec]`. Pass every schedule that runs and what was skipped (`DoseDueSlots.skippedSlotKeys`), so that a
    /// dose taken before its time, or skipped, is not projected as well.
    public static func evaluateHorizon(
        compound: PkCompoundSpec,
        confirmedDoses: [PkDoseInput],
        schedule: DoseSchedule,
        running: [DoseSchedule] = [],
        skippedSlotKeys: Set<String> = [],
        startEpochSec: Int64,
        endEpochSec: Int64,
        asOfEpochSec: Int64,
        stepSec: Int64 = 3_600,
        mealEpochsSec: [Int64] = [],
        zone: PkZone
    ) throws -> PkHorizonEvaluation? {
        try pkRequire(stepSec > 0 && endEpochSec >= startEpochSec, "Invalid horizon window or stepSec")
        switch compound.model {
        case .bateman1Comp, .bimodalRelease: break
        default: return nil
        }
        let history = confirmedDoses.filter { $0.takenAtEpochSec <= asOfEpochSec }
        let (usable, leftOut) = compound.usable(history)
        let (planned, progress) = try plan(
            schedule: schedule, running: running, doses: history.map(ScheduleDose.init), skippedSlotKeys: skippedSlotKeys, afterEpochSec: asOfEpochSec,
            untilEpochSec: endEpochSec, asOfEpochSec: asOfEpochSec, zone: zone)
        let allInputs = usable + planned.map(\.doseInput)
        let sortedMeals = PkSolver.sortMealEpochs(mealEpochsSec)
        let resolved = try allInputs.compactMap {
            try PkSolver.resolveDoseKinetics(compound, $0, sortedMealEpochsSec: sortedMeals, routeKineticsMode: .routeAware)
        }

        let isKnownSoFar = leftOut == nil || !usable.isEmpty
        let ts = PkEngine.sampleGrid(startEpochSec, endEpochSec, stepSec).filter { isKnownSoFar || $0 > asOfEpochSec }
        let (centralArr, totalArr) = try PkSolver.evaluateSuperpositionSeries(resolved, ts)
        var points: [HorizonCurvePoint] = []
        points.reserveCapacity(ts.count)
        var overallPeak = 0.0
        var overallTrough = Double.infinity
        for idx in ts.indices {
            let c = centralArr[idx]
            if c > overallPeak { overallPeak = c }
            if c < overallTrough { overallTrough = c }
            points.append(HorizonCurvePoint(epochSec: ts[idx], centralCanonical: c, totalCanonical: totalArr[idx],
                                            isProjected: ts[idx] > asOfEpochSec))
        }
        if !overallTrough.isFinite { overallTrough = 0.0 }

        let firstDay = DoseDueSlots.logicalDay(nowSec: startEpochSec, zone: zone)
        let lastDay = DoseDueSlots.logicalDay(nowSec: endEpochSec, zone: zone)
        let plannedByDay = Dictionary(grouping: planned, by: \.dayIso)
        var days: [HorizonDayBand] = []

        for epochDay in firstDay.epochDay...lastDay.epochDay {
            let day = PkLocalDate(epochDay: epochDay)
            let window = DoseDueSlots.logicalDayWindow(day, zone: zone)
            let dayPts = points.filter { $0.epochSec >= window.start && $0.epochSec < window.end }
            let dayPeak = dayPts.map(\.centralCanonical).max()
            let dayTrough = dayPts.map(\.centralCanonical).min()

            let plannedForDay = plannedByDay[day.description] ?? []
            let plannedCanonical = plannedForDay.reduce(0.0) { $0 + $1.quantity.toCanonical() }

            let dayStep = progress.step(on: day)
            let kind = dayKind(schedule: schedule, step: dayStep, day: day, zone: zone)
            let label = dayStep?.shownLabel
            days.append(HorizonDayBand(
                dayIso: day.description, kind: kind, stepIndex: dayStep?.stepIndex, stepLabel: label,
                plannedDoseCanonical: plannedCanonical, peakCanonical: dayPeak, troughCanonical: dayTrough))
        }

        return PkHorizonEvaluation(
            compoundId: compound.id, displayUnit: compound.unitFamily.canonicalUnit,
            startEpochSec: startEpochSec, endEpochSec: endEpochSec, asOfEpochSec: asOfEpochSec,
            plannedDoses: planned, points: points, days: days,
            overallPeakCanonical: overallPeak, overallTroughCanonical: overallTrough, dosesLeftOut: leftOut)
    }

    /// Pure deterministic draft preview for Program Studio: evaluates an unsaved `DoseSchedule` draft
    /// across inclusive `[fromDayIso, toDayIso]` (e.g. 84 inclusive days `2026-11-22..2027-02-13` ->
    /// `2,017` ordinary / `2,016` spring 23h DST / `2,018` fall 25h DST hourly points). Never writes to any store.
    package static func draftPreview(
        compound: PkCompoundSpec,
        schedule: DoseSchedule,
        confirmedDoses: [PkDoseInput] = [],
        fromDayIso: String,
        toDayIso: String,
        asOfEpochSec: Int64,
        stepSec: Int64 = 3_600,
        mealEpochsSec: [Int64] = [],
        zone: PkZone
    ) throws -> PkHorizonEvaluation? {
        guard let fromDate = PkLocalDate(iso: fromDayIso),
              let toDate = PkLocalDate(iso: toDayIso),
              fromDate.epochDay <= toDate.epochDay else {
            throw PkInvalidArgument("Invalid draft preview date range from='\(fromDayIso)' to='\(toDayIso)'")
        }
        let startEpoch = DoseDueSlots.logicalDayWindow(fromDate, zone: zone).start
        let endEpoch = DoseDueSlots.logicalDayWindow(toDate, zone: zone).end - 1
        return try evaluateHorizon(
            compound: compound,
            confirmedDoses: confirmedDoses,
            schedule: schedule,
            startEpochSec: startEpoch,
            endEpochSec: endEpoch,
            asOfEpochSec: asOfEpochSec,
            stepSec: max(900, stepSec),
            mealEpochsSec: mealEpochsSec,
            zone: zone
        )
    }
}
