import Foundation
import StrandCore

/// Empirical per-day PK exposure features anchored to actual sleep/nadir/logical-day boundaries (`PkDailyExposureSummary`).
package struct PkCompoundDailyExposure: Sendable, Hashable {
    package let dayIso: String
    package let compoundId: String
    package let peakCanonical: Double
    package let troughCanonical: Double
    package let auc24CanonicalHours: Double
    package let bedtimeCanonical: Double?
    package let nadirCanonical: Double?
    package let hoursSinceLastDose: Double?
    package let cumulative7dDoseCanonical: Double
    package let doseDeltaFromTargetPct: Double?

    package init(dayIso: String, compoundId: String, peakCanonical: Double, troughCanonical: Double,
                auc24CanonicalHours: Double, bedtimeCanonical: Double?, nadirCanonical: Double?,
                hoursSinceLastDose: Double?, cumulative7dDoseCanonical: Double,
                doseDeltaFromTargetPct: Double? = nil) {
        self.dayIso = dayIso
        self.compoundId = compoundId
        self.peakCanonical = peakCanonical
        self.troughCanonical = troughCanonical
        self.auc24CanonicalHours = auc24CanonicalHours
        self.bedtimeCanonical = bedtimeCanonical
        self.nadirCanonical = nadirCanonical
        self.hoursSinceLastDose = hoursSinceLastDose
        self.cumulative7dDoseCanonical = cumulative7dDoseCanonical
        self.doseDeltaFromTargetPct = doseDeltaFromTargetPct
    }
}

package enum PkDailyExposureSummary {
    static let daySeconds: Int64 = 86_400

    /// Evaluates one compound across `days` (`PkLocalDate`) using `doses` (already fetched with `>= max(45d, 6*t½)` lookback): every
    /// one that was taken, and those that cannot be used are in no level and no sum here (`PkCompoundSpec.usable`). There are no days
    /// when nobody can give a level: the compound has no curve, or it was taken and no dose of it can be used.
    package static func evaluate(
        compound: PkCompoundSpec,
        doses: [PkDoseInput],
        days: [PkLocalDate],
        zone: PkZone,
        mealEpochsSec: [Int64] = [],
        bedtimeEpochByDay: [String: Int64] = [:],
        nadirEpochByDay: [String: Int64] = [:],
        targetDailyDoseByDay: [String: Double] = [:],
        stepSec: Int64 = 1_800
    ) throws -> [PkCompoundDailyExposure] {
        let (usable, leftOut) = compound.usable(doses)
        guard !days.isEmpty, leftOut == nil || !usable.isEmpty else { return [] }
        switch compound.model {
        case .bateman1Comp, .bimodalRelease: break
        default: return []
        }
        let sortedMeals = PkSolver.sortMealEpochs(mealEpochsSec)
        let resolved = try usable.compactMap {
            try PkSolver.resolveDoseKinetics(compound, $0, sortedMealEpochsSec: sortedMeals, routeKineticsMode: .routeAware)
        }
        guard !resolved.isEmpty || (doses.isEmpty && leftOut == nil) else { return [] }

        return try days.map { day in
            let rolloverSec = Int64(LogicalDay.defaultRolloverHour) * 3_600
            let dayStart = zone.epochSec(ofLocalSeconds: day.epochDay * daySeconds + rolloverSec)
            let dayEnd = zone.epochSec(ofLocalSeconds: (day.epochDay + 1) * daySeconds + rolloverSec)

            var peak = 0.0
            var trough = Double.infinity
            var auc = 0.0
            if !resolved.isEmpty {
                let ts = PkEngine.sampleGrid(dayStart, dayEnd, stepSec)
                let central = try PkSolver.evaluateSuperpositionSeries(resolved, ts).central
                for i in central.indices {
                    let v = central[i]
                    if v > peak { peak = v }
                    if v < trough { trough = v }
                    if i > 0 {
                        let dtHours = Double(ts[i] - ts[i - 1]) / 3_600.0
                        auc += 0.5 * (central[i - 1] + v) * dtHours
                    }
                }
            }
            if !trough.isFinite { trough = 0.0 }

            let bedtimeEpoch = bedtimeEpochByDay[day.description]
            let bedtimeVal: Double? = try bedtimeEpoch.map { ep in
                resolved.isEmpty ? 0.0 : try PkSolver.evaluateSuperpositionAt(resolved, ep).central
            }
            let nadirEpoch = nadirEpochByDay[day.description]
            let nadirVal: Double? = try nadirEpoch.map { ep in
                resolved.isEmpty ? 0.0 : try PkSolver.evaluateSuperpositionAt(resolved, ep).central
            }

            let referenceEpoch = bedtimeEpoch ?? (dayEnd - 1)
            let latestDose = doses.filter { $0.takenAtEpochSec <= referenceEpoch }.map(\.takenAtEpochSec).max()
            let hoursSinceLast = latestDose.map { Double(referenceEpoch - $0) / 3_600.0 }

            let weekStart = dayStart - 6 * daySeconds
            let dayTotal = usable.filter { $0.takenAtEpochSec >= dayStart && $0.takenAtEpochSec < dayEnd }
                .reduce(0.0) { $0 + $1.quantity.toCanonical() }
            let weekTotal = usable.filter { $0.takenAtEpochSec >= weekStart && $0.takenAtEpochSec < dayEnd }
                .reduce(0.0) { $0 + $1.quantity.toCanonical() }

            let targetDeltaPct: Double? = targetDailyDoseByDay[day.description].flatMap { target in
                target > 0.0 ? ((dayTotal - target) / target) * 100.0 : nil
            }

            return PkCompoundDailyExposure(
                dayIso: day.description,
                compoundId: compound.id,
                peakCanonical: peak,
                troughCanonical: trough,
                auc24CanonicalHours: auc,
                bedtimeCanonical: bedtimeVal,
                nadirCanonical: nadirVal,
                hoursSinceLastDose: hoursSinceLast,
                cumulative7dDoseCanonical: weekTotal,
                doseDeltaFromTargetPct: targetDeltaPct
            )
        }
    }
}
