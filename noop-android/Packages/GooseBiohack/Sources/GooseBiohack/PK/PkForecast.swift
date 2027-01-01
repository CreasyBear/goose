import Foundation

/// Swift port of `biohack-core` `PkForecast.kt`: "Projected if adherent" schedule tails, the 24 h multi-compound chart
/// builder, and the 30d/90d biometric overlay.
///
/// Only confirmed doses (`<= asOfEpochSec`) drive history; planned doses only appear in `isProjected` tails; overlays
/// never sum across compounds or unit families.
///
/// Day model: planned doses land on civil days in the caller's zone (`PkHorizonEngine`), so an 08:00 dose stays at 08:00
/// through a 23 h / 25 h day; only the horizon's far edge is `horizonDays * 86_400 s` away. `zone` has no default: a caller
/// cannot reach the old fixed-second stepping by leaving it out. That stepping survives as `legacyFixedStepPlannedDoses` /
/// `legacyFixedStepAdherentTail` for the frozen Kotlin v5 traces (`GooseBiohackParity`) alone.
package enum PkForecast {
    package static let defaultForecastHorizonDays = 14
    package static let projectedAdherentLabel = "Projected if adherent"

    /// Planned doses from `schedule` in `(asOfEpochSec, asOfEpochSec + horizonDays * 86_400]`, walking each step for its
    /// `durationDays` and continuing the final step while `schedule.active`: DST-safe civil-time expansion,
    /// `cycleOnDays/cycleOffDays`, `endEpochSec`, and `ACTUAL_DOSE_ALIGNED` shifting via `PkHorizonEngine`.
    static func generatePlannedDoses(schedule: DoseSchedule, asOfEpochSec: Int64,
                                            horizonDays: Int = defaultForecastHorizonDays,
                                            zone: PkZone,
                                            confirmedDoses: [PkDoseInput] = []) throws -> [PkDoseInput] {
        try pkRequire(horizonDays > 0, "horizonDays must be > 0")
        if !schedule.active || schedule.steps.isEmpty { return [] }
        return try PkHorizonEngine.generatePlannedDoses(
            schedule: schedule, confirmedDoses: confirmedDoses,
            afterEpochSec: asOfEpochSec, untilEpochSec: try horizonEndEpochSec(asOfEpochSec, horizonDays), zone: zone
        ).map(\.doseInput)
    }

    /// The Kotlin v5 expansion the frozen parity traces were recorded with: steps advance in fixed `86_400 s` days, so a
    /// wall-clock time drifts by an hour across a DST change. Parity checks only; never a screen or a schedule.
    static func legacyFixedStepPlannedDoses(schedule: DoseSchedule, asOfEpochSec: Int64,
                                                   horizonDays: Int = defaultForecastHorizonDays) throws -> [PkDoseInput] {
        try pkRequire(horizonDays > 0, "horizonDays must be > 0")
        if !schedule.active || schedule.steps.isEmpty { return [] }

        let horizonEnd = try horizonEndEpochSec(asOfEpochSec, horizonDays)
        if schedule.startEpochSec > horizonEnd { return [] }

        let orderedSteps = schedule.steps.enumerated()
            .sorted { ($0.element.stepIndex, $0.offset) < ($1.element.stepIndex, $1.offset) }.map(\.element)
        var planned: [PkDoseInput] = []
        var cursor = schedule.startEpochSec
        var seq = 0

        for (idx, step) in orderedSteps.enumerated() {
            let intervalSec = (step.intervalHours * 3600.0).kotlinRoundToLong.coerceAtLeast(60)
            let isFinalStep = idx == orderedSteps.count - 1
            // D34 B1: saturate `cursor + durationDays * 86_400 - 1` instead of trapping on Int64 overflow.
            let stepEnd = isFinalStep ? horizonEnd : min(horizonEnd, saturatingStepEnd(cursor, step.durationDays))

            while cursor <= stepEnd {
                if cursor > asOfEpochSec {
                    seq += 1
                    planned.append(try PkDoseInput(id: "projected_\(schedule.id)_\(seq)", compoundId: schedule.compoundId,
                                                   quantity: step.doseQuantity, takenAtEpochSec: cursor, route: schedule.route,
                                                   formulation: schedule.formulation, fedState: .fasted, doseUnknown: false,
                                                   scheduleId: schedule.id))
                }
                let next = cursor.addingReportingOverflow(intervalSec)
                if next.overflow { return planned }  // D34 B1: the next dose lies past Int64, so past the horizon
                cursor = next.partialValue
            }
            if cursor > horizonEnd { break }
        }
        return planned
    }

    static func saturatingStepEnd(_ cursor: Int64, _ durationDays: Int) -> Int64 {
        let saturated: Int64 = durationDays < 0 ? .min : .max
        let span = Int64(clamping: durationDays).multipliedReportingOverflow(by: 86_400)
        if span.overflow { return saturated }
        let end = cursor.addingReportingOverflow(span.partialValue)
        if end.overflow { return saturated }
        return end.partialValue == .min ? .min : end.partialValue - 1
    }

    /// D34 B1: `asOf + horizonDays * 86_400` with Kotlin's 32-bit `horizonDays`; an Int64 overflow throws instead of trapping.
    static func horizonEndEpochSec(_ asOfEpochSec: Int64, _ horizonDays: Int) throws -> Int64 {
        try pkRequireKotlinInt(horizonDays)
        let end = asOfEpochSec.addingReportingOverflow(Int64(horizonDays) * 86_400)
        try pkRequire(!end.overflow, "forecast horizon overflows epoch seconds")
        return end.partialValue
    }

    /// Dashed tail over `[asOfEpochSec, asOfEpochSec + horizonDays * 86_400]` from confirmed history plus planned doses.
    /// `nil` for non-first-order compounds. A dose that `compound` cannot be solved with is in no level here (`PkCompoundSpec.usable`), and
    /// it still fills its slot of the plan. It once threw, and took the whole answer of every compound with it.
    static func projectAdherentTail(compound: PkCompoundSpec, confirmedDoses: [PkDoseInput], schedule: DoseSchedule,
                                           asOfEpochSec: Int64, horizonDays: Int = defaultForecastHorizonDays,
                                           stepSec: Int64 = 3_600, mealEpochsSec: [Int64] = [],
                                           zone: PkZone) throws -> PkForecastTail? {
        try adherentTail(compound: compound, confirmedDoses: confirmedDoses, schedule: schedule, asOfEpochSec: asOfEpochSec,
                         horizonDays: horizonDays, stepSec: stepSec, mealEpochsSec: mealEpochsSec, mode: .routeAware) { history in
            try generatePlannedDoses(schedule: schedule, asOfEpochSec: asOfEpochSec, horizonDays: horizonDays, zone: zone,
                                     confirmedDoses: history)
        }
    }

    /// `projectAdherentTail` as the frozen Kotlin v5 traces recorded it: `legacyFixedStepPlannedDoses` and the compound's
    /// default kinetics on every route. Parity checks only.
    package static func legacyFixedStepAdherentTail(compound: PkCompoundSpec, confirmedDoses: [PkDoseInput], schedule: DoseSchedule,
                                                   asOfEpochSec: Int64, horizonDays: Int = defaultForecastHorizonDays,
                                                   stepSec: Int64 = 3_600, mealEpochsSec: [Int64] = []) throws -> PkForecastTail? {
        try adherentTail(compound: compound, confirmedDoses: confirmedDoses, schedule: schedule, asOfEpochSec: asOfEpochSec,
                         horizonDays: horizonDays, stepSec: stepSec, mealEpochsSec: mealEpochsSec, mode: .legacyDefaultModel) { _ in
            try legacyFixedStepPlannedDoses(schedule: schedule, asOfEpochSec: asOfEpochSec, horizonDays: horizonDays)
        }
    }

    private static func adherentTail(compound: PkCompoundSpec, confirmedDoses: [PkDoseInput], schedule: DoseSchedule,
                                     asOfEpochSec: Int64, horizonDays: Int, stepSec: Int64, mealEpochsSec: [Int64],
                                     mode: PkRouteKineticsMode,
                                     planned: ([PkDoseInput]) throws -> [PkDoseInput]) throws -> PkForecastTail? {
        try pkRequire(stepSec > 0, "stepSec must be > 0")
        for step in schedule.steps {
            try pkRequire(step.doseQuantity.family == compound.unitFamily,
                          "Unit family mismatch in schedule \(schedule.id) step \(step.stepIndex) for \(compound.id): expected \(compound.unitFamily.rawValue), got \(step.doseQuantity.family.rawValue) (\(step.doseQuantity.unit.symbol))")
        }
        switch compound.model {
        case .bateman1Comp, .bimodalRelease: break
        default: return nil
        }

        let confirmedHistory = confirmedDoses.filter { $0.takenAtEpochSec <= asOfEpochSec }
        let plannedFuture = try planned(confirmedHistory)
        let sortedMeals = PkSolver.sortMealEpochs(mealEpochsSec)
        let resolved = try (compound.usable(confirmedHistory).doses + plannedFuture).compactMap {
            try PkSolver.resolveDoseKinetics(compound, $0, sortedMealEpochsSec: sortedMeals, routeKineticsMode: mode)
        }

        let endEpochSec = try horizonEndEpochSec(asOfEpochSec, horizonDays)
        let ts = PkEngine.sampleGrid(asOfEpochSec, endEpochSec, stepSec)
        let (centralArr, totalArr) = try PkSolver.evaluateSuperpositionSeries(resolved, ts)
        let points = ts.indices.map { PkSamplePoint(epochSec: ts[$0], centralCanonical: centralArr[$0], totalCanonical: totalArr[$0], isProjected: true) }

        return PkForecastTail(compoundId: compound.id, displayUnit: compound.defaultDose.unit, startEpochSec: asOfEpochSec,
                              endEpochSec: endEpochSec, points: points, plannedDoseEpochsSec: plannedFuture.map(\.takenAtEpochSec),
                              label: projectedAdherentLabel)
    }

    /// One active kinetic compound plots in exact units (or MM g/dL for ethanol); two or more switch to non-stacked
    /// `% of own peak` (`0...100`). Saturation and non-kinetic results are left out.
    package static func buildMultiCompoundSeries(_ evaluated: [(PkCompoundSpec, PkCurveResult)]) -> PkMultiCompoundChartData {
        struct RawSeries {
            let spec: PkCompoundSpec
            let displayUnit: DoseUnit?
            let peak: Double
            let points: [PkChartPoint]
        }

        var activeRaw: [RawSeries] = []
        for (spec, result) in evaluated {
            switch result {
            case .systemicMass(let c):
                let unitFactor = c.displayUnit.toCanonicalFactor
                let pts = c.points.map { PkChartPoint($0.epochSec, $0.centralCanonical / unitFactor) }
                let peakInDisplay = c.peakCanonical / unitFactor
                if peakInDisplay > 0.0 && !pts.isEmpty { activeRaw.append(RawSeries(spec: spec, displayUnit: c.displayUnit, peak: peakInDisplay, points: pts)) }
            case .ethanolBac(let c):
                let pts = c.points.map { PkChartPoint($0.epochSec, $0.michaelisMentenGdL) }
                if c.peakMichaelisMentenBacGdL > 0.0 && !pts.isEmpty {
                    activeRaw.append(RawSeries(spec: spec, displayUnit: nil, peak: c.peakMichaelisMentenBacGdL, points: pts))
                }
            case .phaseEnvelope(let c):
                let pts = c.points.map { PkChartPoint($0.epochSec, ($0.centralCanonical * 100.0).coerceIn(0.0, 100.0)) }
                let peak = (c.peakIntensity * 100.0).coerceIn(0.0, 100.0)
                if peak > 0.0 && !pts.isEmpty { activeRaw.append(RawSeries(spec: spec, displayUnit: nil, peak: peak, points: pts)) }
            case .saturationTimeline, .nonKinetic:
                break  // Refused from the acute mass/BAC overlay.
            }
        }

        if activeRaw.count <= 1 {
            return PkMultiCompoundChartData(yAxisMode: .exactSingleCompound, series: activeRaw.map {
                PkNormalizedSeries(compoundId: $0.spec.id, compoundName: $0.spec.name, displayUnit: $0.displayUnit,
                                   peakValue: $0.peak, points: $0.points)
            })
        }
        return PkMultiCompoundChartData(yAxisMode: .normalizedPctOfPeak, series: activeRaw.map { raw in
            PkNormalizedSeries(compoundId: raw.spec.id, compoundName: raw.spec.name, displayUnit: raw.displayUnit,
                               peakValue: raw.peak,
                               points: raw.points.map { PkChartPoint($0.epochSec, (($0.value / raw.peak) * 100.0).coerceIn(0.0, 100.0)) })
        })
    }

    /// Daily PK load (mean / peak / trough) next to daily RHR and HRV over `[windowStartDayIso, windowEndDayIso]`, 04:00 days, with
    /// pre-start baseline vs recent-14-day deltas. Callers pass doses loaded `PkSteadyState.recommendedLookbackSec`
    /// before the window so left-edge tails are exact. `zone` is explicit (H9); a malformed ISO day throws. `daysNeeded` says
    /// how many days with a value a mean over that many days rests on: the app gives `MeanStretch`, Kotlin's engine had no such rule.
    package static func evaluateBiometricOverlay(compound: PkCompoundSpec, confirmedDoses: [PkDoseInput],
                                                dailyRhrBpm: [String: Double], dailyHrvMs: [String: Double],
                                                windowStartDayIso: String, windowEndDayIso: String, mealEpochsSec: [Int64] = [],
                                                titrationMarkersByDay: [String: String] = [:],
                                                zone: PkZone,
                                                routeKineticsMode: PkRouteKineticsMode = .routeAware,
                                                daysNeeded: (Int) -> Int = { _ in 1 }) throws -> PkBiometricOverlaySummary {
        let confirmedDoses = try confirmedDoses.map { $0.doseUnknown ? $0 : try PkSolver.measured(compound, $0) }
        guard let startDay = PkLocalDate(iso: windowStartDayIso) else { throw PkInvalidArgument("Text '\(windowStartDayIso)' could not be parsed") }
        guard let endDay = PkLocalDate(iso: windowEndDayIso) else { throw PkInvalidArgument("Text '\(windowEndDayIso)' could not be parsed") }
        if endDay < startDay {
            return PkBiometricOverlaySummary(compoundId: compound.id, days: [], preStartBaselineRhrBpm: nil, recent14dMeanRhrBpm: nil,
                                             deltaRhrBpm: nil, preStartBaselineHrvMs: nil, recent14dMeanHrvMs: nil, deltaHrvMs: nil)
        }

        let sortedMeals = PkSolver.sortMealEpochs(mealEpochsSec)
        let resolved = try confirmedDoses.compactMap {
            try PkSolver.resolveDoseKinetics(compound, $0, sortedMealEpochsSec: sortedMeals, routeKineticsMode: routeKineticsMode)
        }
        let firstDoseDay = confirmedDoses
            .filter { !$0.doseUnknown && $0.quantity.toCanonical() > 0.0 }
            .map { DoseDueSlots.logicalDay(nowSec: $0.takenAtEpochSec, zone: $0.captureZoneOr(zone)) }
            .min()

        // Step-up markers only for scheduled or multi-week titration compounds, never acute fluctuations.
        var autoStepMarkers: [String: String] = [:]
        let isTitrationEligibleCompound = (compound.halfLifeHours ?? 0.0) > 24.0 || !compound.titrationCadence.isEmpty
        let titrationDoses = confirmedDoses.enumerated()
            .filter { !$0.element.doseUnknown && $0.element.quantity.toCanonical() > 0.0
                && ($0.element.scheduleId != nil || isTitrationEligibleCompound) }
            .sorted { ($0.element.takenAtEpochSec, $0.offset) < ($1.element.takenAtEpochSec, $1.offset) }
            .map(\.element)
        var lastDose: DoseQuantity? = nil
        for d in titrationDoses {
            if let last = lastDose, abs(d.quantity.toCanonical() - last.toCanonical()) > 1e-6 {
                let dayIso = DoseDueSlots.logicalDay(nowSec: d.takenAtEpochSec, zone: d.captureZoneOr(zone)).description
                autoStepMarkers[dayIso] = "\(last.exactText) → \(d.quantity.exactText)"
            }
            lastDose = d.quantity
        }

        let numDays = Int(endDay.epochDay - startDay.epochDay + 1)
        let stepSec: Int64 = 4 * 3_600
        var epochList: [Int64] = []
        epochList.reserveCapacity(numDays * 7 + 1)
        var dayStartIndices = [Int](repeating: 0, count: numDays)
        var dayEndIndices = [Int](repeating: 0, count: numDays)
        var dayDurationsSec = [Double](repeating: 0, count: numDays)

        // Each 04:00 day [dayStart, dayEnd) follows DST 23 h / 25 h days while sample epochs stay non-decreasing.
        epochList.append(DoseDueSlots.logicalDayWindow(startDay, zone: zone).start)
        var buildDay = startDay
        for d in 0..<numDays {
            let dayStartEpoch = epochList[epochList.count - 1]
            let dayEndEpoch = max(dayStartEpoch, DoseDueSlots.logicalDayWindow(buildDay, zone: zone).end)
            dayStartIndices[d] = epochList.count - 1
            var sampleEpoch = dayStartEpoch + stepSec
            while sampleEpoch < dayEndEpoch {
                epochList.append(sampleEpoch)
                sampleEpoch += stepSec
            }
            if dayEndEpoch > epochList[epochList.count - 1] { epochList.append(dayEndEpoch) }
            dayEndIndices[d] = epochList.count - 1
            dayDurationsSec[d] = Double((dayEndEpoch - dayStartEpoch).coerceAtLeast(1))
            buildDay = buildDay.plusDays(1)
        }

        let gridCentral = try PkSolver.evaluateSuperpositionSeries(resolved, epochList).central

        var dayPoints: [PkBiometricDayPoint] = []
        dayPoints.reserveCapacity(numDays)
        var day = startDay
        for dayIdx in 0..<numDays {
            let sIdx = dayStartIndices[dayIdx]
            let eIdx = dayEndIndices[dayIdx]
            var weightedArea = 0.0
            var peakCentral = gridCentral[sIdx]
            var troughCentral = gridCentral[sIdx]
            for k in sIdx..<eIdx {
                let c0 = gridCentral[k]
                let c1 = gridCentral[k + 1]
                let dt = Double(epochList[k + 1] - epochList[k])
                weightedArea += 0.5 * (c0 + c1) * dt
                if c1 > peakCentral { peakCentral = c1 }
                if c1 < troughCentral { troughCentral = c1 }
            }
            if !troughCentral.isFinite { troughCentral = 0.0 }
            let iso = day.description
            dayPoints.append(PkBiometricDayPoint(dayIso: iso, pkMeanCanonical: weightedArea / dayDurationsSec[dayIdx],
                                                 pkPeakCanonical: peakCentral, pkTroughCanonical: troughCentral,
                                                 restingHrBpm: dailyRhrBpm[iso], hrvMs: dailyHrvMs[iso],
                                                 titrationStepLabel: titrationMarkersByDay[iso] ?? autoStepMarkers[iso]))
            day = day.plusDays(1)
        }

        // ISO dates compare correctly as strings; Kotlin compares them by UTF-16 code unit.
        let preStartDays = firstDoseDay.map { first in dayPoints.filter { String.kotlinLess($0.dayIso, first.description) } } ?? []
        let recent14Days = dayPoints.suffix(14)

        func average(_ values: [Double], over days: Int) -> Double? {
            values.count >= max(1, daysNeeded(days)) ? values.reduce(0.0, +) / Double(values.count) : nil
        }
        let preRhrValues = preStartDays.compactMap(\.restingHrBpm), recRhrValues = recent14Days.compactMap(\.restingHrBpm)
        let preHrvValues = preStartDays.compactMap(\.hrvMs), recHrvValues = recent14Days.compactMap(\.hrvMs)
        let preRhr = average(preRhrValues, over: preStartDays.count), recRhr = average(recRhrValues, over: recent14Days.count)
        let preHrv = average(preHrvValues, over: preStartDays.count), recHrv = average(recHrvValues, over: recent14Days.count)

        return PkBiometricOverlaySummary(compoundId: compound.id, days: dayPoints, preStartBaselineRhrBpm: preRhr,
                                         recent14dMeanRhrBpm: recRhr, deltaRhrBpm: preRhr.flatMap { p in recRhr.map { $0 - p } },
                                         preStartBaselineHrvMs: preHrv, recent14dMeanHrvMs: recHrv,
                                         deltaHrvMs: preHrv.flatMap { p in recHrv.map { $0 - p } },
                                         preStartRhrDays: preRhrValues.count, recentRhrDays: recRhrValues.count,
                                         preStartHrvDays: preHrvValues.count, recentHrvDays: recHrvValues.count)
    }
}
