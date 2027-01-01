import Foundation
import enum StrandAnalytics.MeanStretch

public struct BodyWeightDaySample: Sendable, Hashable {
    public let dayIso: String
    public let weightKg: Double

    public init(dayIso: String, weightKg: Double) {
        self.dayIso = dayIso
        self.weightKg = weightKg
    }
}

public struct MetricDeltaSummary: Sendable, Hashable {
    public let baselineMean: Double?
    public let baselineMedian: Double?
    public let baselineIqr: Double?
    public let onProgramMean: Double?
    public let onProgramMedian: Double?
    public let onProgramIqr: Double?
    public let deltaMean: Double?
    public let baselineSampleCount: Int
    public let onProgramSampleCount: Int

    /// The fewest readings of each side (`MeanStretch`). A side with fewer has its count and no number.
    public let baselineNeeded: Int
    public let onProgramNeeded: Int

    /// One of the two sides is too short, so there is no change to show.
    public var isAbstained: Bool { deltaMean == nil }

    /// `baseline` and `onProgram` are the stretches that the two sides cover, with the days that have no reading.
    public init(baselineValues: [Double], baseline: MeanStretch, onProgramValues: [Double], onProgram: MeanStretch) {
        let baseClean = baselineValues.filter(\.isFinite).sorted()
        let progClean = onProgramValues.filter(\.isFinite).sorted()
        self.baselineSampleCount = baseClean.count
        self.onProgramSampleCount = progClean.count
        self.baselineNeeded = baseline.daysNeeded
        self.onProgramNeeded = onProgram.daysNeeded
        let before = baseline.mean(baseClean), during = onProgram.mean(progClean)
        self.baselineMean = before
        self.onProgramMean = during
        self.baselineMedian = before == nil ? nil : Self.median(baseClean)
        self.baselineIqr = before == nil ? nil : Self.iqr(baseClean)
        self.onProgramMedian = during == nil ? nil : Self.median(progClean)
        self.onProgramIqr = during == nil ? nil : Self.iqr(progClean)
        self.deltaMean = during.flatMap { now in before.map { now - $0 } }
    }

    private static func percentile(_ sorted: [Double], _ p: Double) -> Double? {
        guard !sorted.isEmpty else { return nil }
        if sorted.count == 1 { return sorted[0] }
        let idx = p * Double(sorted.count - 1)
        let lo = Int(floor(idx))
        let hi = Int(ceil(idx))
        if lo == hi { return sorted[lo] }
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (idx - Double(lo))
    }

    private static func median(_ sorted: [Double]) -> Double? { percentile(sorted, 0.5) }

    private static func iqr(_ sorted: [Double]) -> Double? {
        guard sorted.count >= 2, let q1 = percentile(sorted, 0.25), let q3 = percentile(sorted, 0.75) else { return nil }
        return q3 - q1
    }
}

public struct PeakVsTroughComparison: Sendable, Hashable {
    public let compoundId: String
    public let peakDayCount: Int
    public let troughDayCount: Int
    public let peakRhrMean: Double?
    public let troughRhrMean: Double?
    public let peakHrvMean: Double?
    public let troughHrvMean: Double?
    public let peakRecoveryMean: Double?
    public let troughRecoveryMean: Double?
    /// The nights with a reading that each mean rests on. With fewer than half of the days of its side there is no mean
    /// (`MeanStretch`).
    public let peakRhrNights: Int, troughRhrNights: Int
    public let peakHrvNights: Int, troughHrvNights: Int
    public let peakRecoveryNights: Int, troughRecoveryNights: Int

    public init(compoundId: String, peakDayCount: Int, troughDayCount: Int,
                peakRhr: [Double], troughRhr: [Double], peakHrv: [Double], troughHrv: [Double],
                peakRecovery: [Double], troughRecovery: [Double]) {
        let peak = MeanStretch(days: peakDayCount), trough = MeanStretch(days: troughDayCount)
        self.compoundId = compoundId
        self.peakDayCount = peakDayCount
        self.troughDayCount = troughDayCount
        self.peakRhrMean = peak.mean(peakRhr)
        self.troughRhrMean = trough.mean(troughRhr)
        self.peakHrvMean = peak.mean(peakHrv)
        self.troughHrvMean = trough.mean(troughHrv)
        self.peakRecoveryMean = peak.mean(peakRecovery)
        self.troughRecoveryMean = trough.mean(troughRecovery)
        self.peakRhrNights = peakRhr.count
        self.troughRhrNights = troughRhr.count
        self.peakHrvNights = peakHrv.count
        self.troughHrvNights = troughHrv.count
        self.peakRecoveryNights = peakRecovery.count
        self.troughRecoveryNights = troughRecovery.count
    }
}

public struct ProgramStepRollup: Sendable, Hashable {
    public let stepIndex: Int
    public let stepLabel: String
    public let daysInPhase: Int
    public let dosesTaken: Int
    public let dosesPlanned: Int
    public let adherencePct: Double?
    /// Of the doses that can be used, in the unit the compound is measured in. Nil when there is none.
    public let meanActualDoseCanonical: Double?
    public let meanPeakExposure: Double?
    public let meanTroughExposure: Double?
    public let rhrDelta: MetricDeltaSummary
    public let hrvDelta: MetricDeltaSummary
    public let recoveryDelta: MetricDeltaSummary
    public let deepDelta: MetricDeltaSummary
    public let remDelta: MetricDeltaSummary
    public let stressDelta: MetricDeltaSummary
    public let hrNadirShiftMinDelta: MetricDeltaSummary
    public let bodyWeightKgDelta: MetricDeltaSummary

    public init(stepIndex: Int, stepLabel: String, daysInPhase: Int, dosesTaken: Int, dosesPlanned: Int,
                adherencePct: Double?, meanActualDoseCanonical: Double?, meanPeakExposure: Double?,
                meanTroughExposure: Double?, rhrDelta: MetricDeltaSummary, hrvDelta: MetricDeltaSummary,
                recoveryDelta: MetricDeltaSummary, deepDelta: MetricDeltaSummary, remDelta: MetricDeltaSummary,
                stressDelta: MetricDeltaSummary, hrNadirShiftMinDelta: MetricDeltaSummary,
                bodyWeightKgDelta: MetricDeltaSummary) {
        self.stepIndex = stepIndex
        self.stepLabel = stepLabel
        self.daysInPhase = daysInPhase
        self.dosesTaken = dosesTaken
        self.dosesPlanned = dosesPlanned
        self.adherencePct = adherencePct
        self.meanActualDoseCanonical = meanActualDoseCanonical
        self.meanPeakExposure = meanPeakExposure
        self.meanTroughExposure = meanTroughExposure
        self.rhrDelta = rhrDelta
        self.hrvDelta = hrvDelta
        self.recoveryDelta = recoveryDelta
        self.deepDelta = deepDelta
        self.remDelta = remDelta
        self.stressDelta = stressDelta
        self.hrNadirShiftMinDelta = hrNadirShiftMinDelta
        self.bodyWeightKgDelta = bodyWeightKgDelta
    }
}

public struct ProgramResponseSummary: Sendable, Hashable {
    public let programId: String
    public let title: String
    public let startDayIso: String
    public let endDayIso: String?
    public let preProgramBaselineDays: Int
    public let onProgramMetricDays: Int
    public let progressBanner: String?
    public let dosesTaken: Int
    public let dosesPlanned: Int
    public let adherencePct: Double?
    public let overallRhrDelta: MetricDeltaSummary
    public let overallHrvDelta: MetricDeltaSummary
    public let overallRecoveryDelta: MetricDeltaSummary
    public let overallDeepDelta: MetricDeltaSummary
    public let overallRemDelta: MetricDeltaSummary
    public let overallStressDelta: MetricDeltaSummary
    public let overallHrNadirShiftMinDelta: MetricDeltaSummary
    public let bodyWeightKgDelta: MetricDeltaSummary
    public let peakDaysVsTroughDays: PeakVsTroughComparison?
    public let stepRollups: [ProgramStepRollup]
    public let biomarkerDeltas: [BiomarkerLongitudinalDelta]
    public let trialStatusBadge: String?
    public let trialState: ProtocolState?
    public let evidenceEntry: EvidenceEntry?
    /// The doses of the program's compound that are in none of its levels and means. They count as taken all the same.
    public let dosesLeftOut: DosesLeftOut?

    public init(programId: String, title: String, startDayIso: String, endDayIso: String?,
                preProgramBaselineDays: Int, onProgramMetricDays: Int, progressBanner: String?,
                dosesTaken: Int, dosesPlanned: Int, adherencePct: Double?,
                overallRhrDelta: MetricDeltaSummary, overallHrvDelta: MetricDeltaSummary,
                overallRecoveryDelta: MetricDeltaSummary, overallDeepDelta: MetricDeltaSummary,
                overallRemDelta: MetricDeltaSummary, overallStressDelta: MetricDeltaSummary,
                overallHrNadirShiftMinDelta: MetricDeltaSummary, bodyWeightKgDelta: MetricDeltaSummary,
                peakDaysVsTroughDays: PeakVsTroughComparison?, stepRollups: [ProgramStepRollup],
                biomarkerDeltas: [BiomarkerLongitudinalDelta], trialStatusBadge: String?,
                trialState: ProtocolState?, evidenceEntry: EvidenceEntry?, dosesLeftOut: DosesLeftOut? = nil) {
        self.programId = programId
        self.title = title
        self.startDayIso = startDayIso
        self.endDayIso = endDayIso
        self.preProgramBaselineDays = preProgramBaselineDays
        self.onProgramMetricDays = onProgramMetricDays
        self.progressBanner = progressBanner
        self.dosesTaken = dosesTaken
        self.dosesPlanned = dosesPlanned
        self.adherencePct = adherencePct
        self.overallRhrDelta = overallRhrDelta
        self.overallHrvDelta = overallHrvDelta
        self.overallRecoveryDelta = overallRecoveryDelta
        self.overallDeepDelta = overallDeepDelta
        self.overallRemDelta = overallRemDelta
        self.overallStressDelta = overallStressDelta
        self.overallHrNadirShiftMinDelta = overallHrNadirShiftMinDelta
        self.bodyWeightKgDelta = bodyWeightKgDelta
        self.peakDaysVsTroughDays = peakDaysVsTroughDays
        self.stepRollups = stepRollups
        self.biomarkerDeltas = biomarkerDeltas
        self.trialStatusBadge = trialStatusBadge
        self.trialState = trialState
        self.evidenceEntry = evidenceEntry
        self.dosesLeftOut = dosesLeftOut
    }
}

/// Evaluates empirical body response for a program against its own 14-day pre-program baseline.
/// Strictly observational; missing telemetry/weight/biomarkers remain nil / abstained — never fabricated.
/// A side with fewer readings than its stretch needs (`MeanStretch`) has its count and no number: 7 nights of the 14 before, and
/// half of the days on the program. Body weight is measured by hand, so it needs 2 weigh-ins on each side.
///
/// Its share of doses taken is the calendar's own (`AdherenceCalendarEvaluator`), so `schedules` are all that run and `skippedSlotKeys` what
/// was skipped: a dose of another program of the same compound is not counted for this one.
///
/// `leavingOut` are the rest and sick days (`CoreRead.daysLeftOut`): they are on neither side, and in neither count. nil when
/// they could not be read. Then nothing is compared, and `progressBanner` says that instead of how many days there are.
public enum ProgramResponseRollup {
    public static let defaultBaselineDays = 14

    public static func evaluate(
        program: ProgramRecord,
        schedules: [DoseSchedule],
        doses allDoses: [DoseEvent],
        compoundSpecs: [PkCompoundSpec],
        metrics: [WearableDayObservationInput],
        bodyWeights: [BodyWeightDaySample] = [],
        biomarkerPanels: [BiomarkerPanel] = [],
        trial: TrialRecord? = nil,
        evidence: [EvidenceEntry] = [],
        todayIso: String,
        nowEpochSec: Int64? = nil,
        zone: PkZone,
        baselineDays: Int = defaultBaselineDays,
        leavingOut: Set<String>? = [],
        skippedSlotKeys: Set<String> = []
    ) throws -> ProgramResponseSummary {
        let comparedMetrics = leavingOut.map { out in metrics.filter { !out.contains($0.dayIso) } } ?? []
        let comparedWeights = leavingOut.map { out in bodyWeights.filter { !out.contains($0.dayIso) } } ?? []
        guard let startDate = PkLocalDate(iso: program.startDayIso),
              let todayDate = PkLocalDate(iso: todayIso) else {
            throw PkInvalidArgument("Invalid program dates start='\(program.startDayIso)' today='\(todayIso)'")
        }
        // A dose stamped after the instant the rollup is read at has not been taken.
        let doses = nowEpochSec.map { now in allDoses.filter { $0.takenAtEpochSec <= now } } ?? allDoses
        let endDate = program.endDayIso.flatMap(PkLocalDate.init(iso:))
            .map { $0.epochDay < todayDate.epochDay ? $0 : todayDate } ?? todayDate
        let progSchedules = schedules.filter { $0.programId == program.id }
        let baselineStart = startDate.plusDays(-Int64(max(1, baselineDays)))
        let baselineEnd = startDate.plusDays(-1)

        let metricsByDay = Dictionary(uniqueKeysWithValues: comparedMetrics.map { ($0.dayIso, $0) })
        let baselineDaysList = (baselineStart.epochDay...baselineEnd.epochDay).compactMap {
            metricsByDay[PkLocalDate(epochDay: $0).description]
        }
        let onProgramDaysList: [WearableDayObservationInput] = endDate.epochDay >= startDate.epochDay
            ? (startDate.epochDay...endDate.epochDay).compactMap { metricsByDay[PkLocalDate(epochDay: $0).description] }
            : []

        let baselineWeights = comparedWeights.filter {
            guard let d = PkLocalDate(iso: $0.dayIso) else { return false }
            return d.epochDay >= baselineStart.epochDay && d.epochDay <= baselineEnd.epochDay
        }.map(\.weightKg)
        let onProgramWeights = comparedWeights.filter {
            guard let d = PkLocalDate(iso: $0.dayIso) else { return false }
            return d.epochDay >= startDate.epochDay && d.epochDay <= endDate.epochDay
        }.map(\.weightKg)

        let before = MeanStretch(days: Int(baselineEnd.epochDay - baselineStart.epochDay) + 1)
        let programDays = max(0, Int(endDate.epochDay - startDate.epochDay) + 1), during = MeanStretch(days: programDays)
        /// `days` is how long the part of the program is that `subset` comes from.
        func delta(_ extract: (WearableDayObservationInput) -> Double?, subset: [WearableDayObservationInput],
                   days: Int? = nil) -> MetricDeltaSummary {
            MetricDeltaSummary(baselineValues: baselineDaysList.compactMap(extract), baseline: before,
                               onProgramValues: subset.compactMap(extract), onProgram: MeanStretch(days: days ?? programDays))
        }
        func weightChange(_ onProgram: [Double], days: Int) -> MetricDeltaSummary {
            MetricDeltaSummary(baselineValues: baselineWeights, baseline: .byHand(days: before.length),
                               onProgramValues: onProgram, onProgram: .byHand(days: days))
        }

        let overallRhr = delta(\.restingHrBpm, subset: onProgramDaysList)
        let overallHrv = delta(\.hrvMs, subset: onProgramDaysList)
        let overallRec = delta(\.recoveryPct, subset: onProgramDaysList)
        let overallDeep = delta(\.deepSleepMin, subset: onProgramDaysList)
        let overallRem = delta(\.remSleepMin, subset: onProgramDaysList)
        let overallStress = delta(\.stressMean, subset: onProgramDaysList)
        let overallNadir = delta(\.hrNadirShiftMin, subset: onProgramDaysList)
        let weightDelta = weightChange(onProgramWeights, days: programDays)

        // Adherence over [startDate, endDate]
        let effectiveEndIso = endDate.epochDay >= startDate.epochDay ? endDate.description : startDate.description
        let adherenceSummary = try AdherenceCalendarEvaluator.evaluate(
            schedules: schedules, doses: doses, fromDayIso: program.startDayIso,
            toDayIso: effectiveEndIso, todayIso: todayIso, nowEpochSec: nowEpochSec, zone: zone, skippedSlotKeys: skippedSlotKeys,
            only: Set(progSchedules.map(\.id)))

        // PK exposure summary for primary kinetic schedule/compound if available.
        let primarySched = progSchedules.first
        let primarySpec: PkCompoundSpec? = primarySched.flatMap { sched in
            PkCompoundCatalog.spec(sched.compoundId, customCompounds: compoundSpecs)
        }
        var exposuresByDay: [String: PkCompoundDailyExposure] = [:]
        var peakVsTrough: PeakVsTroughComparison? = nil
        var leftOut: DosesLeftOut? = nil
        if let spec = primarySpec, endDate.epochDay >= startDate.epochDay {
            let maxHalf = spec.halfLifeHours ?? 0.0
            let lookbackSec = try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: max(24.0, maxHalf))
            let winStartEpoch = zone.epochSec(ofLocalSeconds: startDate.epochDay * 86_400) - lookbackSec
            let winEndEpoch = zone.epochSec(ofLocalSeconds: (endDate.epochDay + 1) * 86_400)
            let compoundInputs = try doses.filter {
                $0.takenAtEpochSec >= winStartEpoch && $0.takenAtEpochSec <= winEndEpoch
                    && DoseDueSlots.canonicalCompoundId($0.compoundId).equalsIgnoreCase(spec.id)
            }.map { try $0.toPkDoseInput() }
            let dayObjs = (startDate.epochDay...endDate.epochDay).map { PkLocalDate(epochDay: $0) }
            leftOut = spec.usable(compoundInputs).leftOut
            let evals = try PkDailyExposureSummary.evaluate(compound: spec, doses: compoundInputs, days: dayObjs, zone: zone)
            for e in evals { exposuresByDay[e.dayIso] = e }

            let sortedByPeak = evals.filter { $0.peakCanonical > 0.0 }.sorted { $0.peakCanonical < $1.peakCanonical }
            // A dose that is in no level makes its days look like days of little, and they would be ranked as that.
            if leftOut == nil, sortedByPeak.count >= 4 {
                let third = max(1, sortedByPeak.count / 3)
                let troughSet = sortedByPeak.prefix(third).map(\.dayIso)
                let peakSet = sortedByPeak.suffix(third).map(\.dayIso)
                // A day's level is answered by the night after it, not by the one that ended that morning.
                func nights(_ isos: [String], _ f: (WearableDayObservationInput) -> Double?) -> [Double] {
                    isos.compactMap(PkLocalDate.init(iso:))
                        .compactMap { metricsByDay[DoseDueSlots.nightDay(afterDoseOn: $0).description] }.compactMap(f)
                }
                peakVsTrough = PeakVsTroughComparison(
                    compoundId: spec.id, peakDayCount: peakSet.count, troughDayCount: troughSet.count,
                    peakRhr: nights(peakSet, \.restingHrBpm), troughRhr: nights(troughSet, \.restingHrBpm),
                    peakHrv: nights(peakSet, \.hrvMs), troughHrv: nights(troughSet, \.hrvMs),
                    peakRecovery: nights(peakSet, \.recoveryPct), troughRecovery: nights(troughSet, \.recoveryPct))
            }
        }

        // Per-step rollups along primary schedule's titration steps.
        var stepRollups: [ProgramStepRollup] = []
        if let sched = primarySched, endDate.epochDay >= startDate.epochDay {
            let progress = ScheduleProgress(schedule: sched, doses: doses.map(ScheduleDose.init), zone: zone)
            var cursor = startDate.epochDay
            let calByDay = Dictionary(uniqueKeysWithValues: adherenceSummary.days.map { ($0.dayIso, $0) })
            for (i, st) in progress.steps.enumerated() {
                guard cursor <= endDate.epochDay, let days = progress.days(ofStepAt: i) else { break }
                let stepEndDay = min(endDate.epochDay, days.last?.epochDay ?? endDate.epochDay)
                // Skipped, or over before the program began.
                if stepEndDay < cursor { continue }
                let stepDayIsos = (cursor...stepEndDay).map { PkLocalDate(epochDay: $0).description }
                let stepMetrics = stepDayIsos.compactMap { metricsByDay[$0] }
                let stepExps = stepDayIsos.compactMap { exposuresByDay[$0] }
                let stepCal = stepDayIsos.compactMap { calByDay[$0] }
                // A dose that can still be taken is in no share, as in the calendar.
                let planned = stepCal.reduce(0) { $0 + $1.dueCount - $1.openCount }
                let taken = stepCal.reduce(0) { $0 + $1.takenCount }
                let stepDoses = doses.filter { d in
                    if let sid = d.scheduleStepIndex, sid != st.stepIndex { return false }
                    guard DoseDueSlots.canonicalCompoundId(d.compoundId).equalsIgnoreCase(DoseDueSlots.canonicalCompoundId(sched.compoundId)) else {
                        return false
                    }
                    let day = DoseDueSlots.logicalDay(nowSec: d.takenAtEpochSec, zone: d.captureZoneOr(zone)).epochDay
                    return day >= cursor && day <= stepEndDay
                }
                let stepUsable = try primarySpec?.usable(stepDoses.map { try $0.toPkDoseInput() }).doses ?? []
                let meanDose = stepUsable.isEmpty ? nil : stepUsable.reduce(0.0) { $0 + $1.quantity.toCanonical() } / Double(stepUsable.count)
                let meanPeak = stepExps.isEmpty ? nil : stepExps.reduce(0.0) { $0 + $1.peakCanonical } / Double(stepExps.count)
                let meanTrough = stepExps.isEmpty ? nil : stepExps.reduce(0.0) { $0 + $1.troughCanonical } / Double(stepExps.count)
                let label = st.shownLabel
                stepRollups.append(ProgramStepRollup(
                    stepIndex: st.stepIndex, stepLabel: label, daysInPhase: stepDayIsos.count,
                    dosesTaken: taken, dosesPlanned: planned,
                    adherencePct: TakenShare.percent(taken: taken, due: planned),
                    meanActualDoseCanonical: meanDose, meanPeakExposure: meanPeak, meanTroughExposure: meanTrough,
                    rhrDelta: delta(\.restingHrBpm, subset: stepMetrics, days: stepDayIsos.count),
                    hrvDelta: delta(\.hrvMs, subset: stepMetrics, days: stepDayIsos.count),
                    recoveryDelta: delta(\.recoveryPct, subset: stepMetrics, days: stepDayIsos.count),
                    deepDelta: delta(\.deepSleepMin, subset: stepMetrics, days: stepDayIsos.count),
                    remDelta: delta(\.remSleepMin, subset: stepMetrics, days: stepDayIsos.count),
                    stressDelta: delta(\.stressMean, subset: stepMetrics, days: stepDayIsos.count),
                    hrNadirShiftMinDelta: delta(\.hrNadirShiftMin, subset: stepMetrics, days: stepDayIsos.count),
                    bodyWeightKgDelta: weightChange(stepDayIsos.flatMap { iso in
                        comparedWeights.filter { $0.dayIso == iso }.map(\.weightKg)
                    }, days: stepDayIsos.count)
                ))
                cursor = stepEndDay + 1
            }
        }

        // Biomarker deltas filtered to panels inside [start - 30d .. end + 7d].
        let bioStart = startDate.plusDays(-30)
        let bioEnd = endDate.plusDays(7)
        let relevantPanels = biomarkerPanels.filter {
            guard let d = PkLocalDate(iso: $0.date) else { return false }
            return d.epochDay >= bioStart.epochDay && d.epochDay <= bioEnd.epochDay
        }
        let bioDeltas = BiomarkerVault.measuredDeltas(relevantPanels)

        let linkedEvidence = trial?.evidence ?? trial.flatMap { tr in
            evidence.first { $0.trialId == tr.protocolSpec.trialId }
        }
        let badge: String? = trial.map { tr in
            if let ev = linkedEvidence { return "\(ev.verdict.rawValue)" }
            return tr.state.rawValue
        }

        let progress: String?
        if leavingOut == nil {
            progress = "NOT LOADED: the rest and sick days could not be read"
        } else if baselineDaysList.count < before.daysNeeded || onProgramDaysList.count < during.daysNeeded {
            progress = "BUILDING: \(baselineDaysList.count)/\(before.length) baseline, needs \(before.daysNeeded)"
                + " · \(onProgramDaysList.count) active days, needs \(during.daysNeeded)"
        } else {
            progress = nil
        }

        return ProgramResponseSummary(
            programId: program.id, title: program.title, startDayIso: program.startDayIso, endDayIso: program.endDayIso,
            preProgramBaselineDays: baselineDaysList.count, onProgramMetricDays: onProgramDaysList.count,
            progressBanner: progress, dosesTaken: adherenceSummary.totalTakenItems,
            dosesPlanned: adherenceSummary.totalDueItems, adherencePct: adherenceSummary.programAdherencePct,
            overallRhrDelta: overallRhr, overallHrvDelta: overallHrv, overallRecoveryDelta: overallRec,
            overallDeepDelta: overallDeep, overallRemDelta: overallRem, overallStressDelta: overallStress,
            overallHrNadirShiftMinDelta: overallNadir, bodyWeightKgDelta: weightDelta,
            peakDaysVsTroughDays: peakVsTrough, stepRollups: stepRollups, biomarkerDeltas: bioDeltas,
            trialStatusBadge: badge, trialState: trial?.state, evidenceEntry: linkedEvidence, dosesLeftOut: leftOut
        )
    }
}
