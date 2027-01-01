import Foundation

// SleepDebt.swift — a recency-weighted sleep-debt estimate over the last 14 nights of the calendar.
//
// Pure, deterministic, DB-free. The previous estimate is part of the following night's need; 55% of any unmet need
// carries forward. Results below ten minutes are cleared.
//
// HONEST by construction (SLEEP-031, SLEEP-032, SLEEP-051):
//   - It is a planning estimate, not a physiological claim. Meeting base need plus
//     the current estimate clears the debt; extra sleep never creates a surplus.
//   - A night with no data is left out. It is not a night slept, and it pays nothing back.
//   - The window is the last 14 nights of the calendar, not the last 14 that have data. So old nights fall out of it
//     by themselves, and a debt does not stand for ever after a break from the strap.
//   - Below 7 nights with data there is no figure at all, only how many there are.
//   - The need is the caller's to give, and never assumed here.

/// One night's contribution to the ledger: its day key, minutes slept, and the
/// signed delta against need (positive = surplus, negative = deficit).
public struct SleepDebtNight: Equatable, Sendable {
    /// "yyyy-MM-dd" day key for the night (as carried on the DailyMetric).
    public let day: String
    /// Total sleep for the night (minutes).
    let sleptMin: Double
    /// Signed delta vs need (minutes): sleptMin − needMin. Positive = surplus.
    package let deltaMin: Double

    public init(day: String, sleptMin: Double, deltaMin: Double) {
        self.day = day; self.sleptMin = sleptMin; self.deltaMin = deltaMin
    }
}

/// The sleep-debt estimate over the last nights of the calendar.
public struct SleepDebtLedger: Equatable, Sendable {
    /// Why there is no balance.
    public enum Missing: String, Codable, Sendable { case noNights, tooFewNights }

    /// Current estimate in the existing signed UI convention: negative = debt,
    /// zero = on target. This model never reports a positive surplus. nil without enough nights (`missing`).
    public let balanceMin: Double?
    /// Per-night contributions, oldest → newest, one per counted night (skipped
    /// nights are absent). The `deltaMin` values are the per-night bar/spark.
    public let nights: [SleepDebtNight]
    /// Personal sleep need (minutes) the ledger was computed against (for labelling).
    public let needMin: Double
    /// The first and the last night of the window ("yyyy-MM-dd"), with data or without. nil when no day was given.
    public let firstDay: String?, lastDay: String?
    /// Nights of the window that have no data.
    package let nightsWithoutData: Int

    public init(balanceMin: Double?, nights: [SleepDebtNight], needMin: Double, firstDay: String? = nil,
                lastDay: String? = nil, nightsWithoutData: Int = 0) {
        self.balanceMin = balanceMin; self.nights = nights; self.needMin = needMin
        self.firstDay = firstDay; self.lastDay = lastDay; self.nightsWithoutData = nightsWithoutData
    }

    /// Number of nights that contributed (nights with usable sleep data).
    public var nightCount: Int { nights.count }
    /// Convenience: true when the net balance is a debt (under need overall).
    public var isDebt: Bool { (balanceMin ?? 0) < 0 }
    /// Magnitude of the balance in minutes, regardless of sign.
    public var magnitudeMin: Double? { balanceMin.map(abs) }
    public var missing: Missing? { balanceMin != nil ? nil : (nights.isEmpty ? .noNights : .tooFewNights) }
}

public enum SleepDebt {

    /// Cap the ledger at the trailing two weeks — recent enough to be actionable,
    /// short enough that one rough patch doesn't read as months of compounding debt.
    package static let defaultWindowNights: Int = 14

    /// Share of the complete unmet need carried into the following night.
    static let debtCarryFactor: Double = 0.55

    /// Calculated debts smaller than this are too small to be actionable.
    static let minimumDebtMin: Double = 10.0

    /// "On target" deadband (minutes): a |balance| under this reads as balanced rather
    /// than as a debt/surplus, so a few stray minutes don't flip the headline.
    package static let onTargetBandMin: Double = minimumDebtMin

    /// Sleep credited toward debt for one day. `mainSleepMin` remains the canonical
    /// main-night total used by Rest and the sleep headline; separately-recorded naps
    /// add repayment credit without changing that canonical figure. A day with no
    /// usable main sleep stays missing, and a malformed negative nap total is ignored.
    ///
    /// This is deliberately arithmetic rather than a physiological model: callers
    /// classify the day's main-night group and pass only asleep minutes from blocks
    /// outside that group. Mirrored value-for-value in Kotlin `SleepDebt`.
    package static func creditedSleepMin(mainSleepMin: Double?, napSleepMin: Double = 0) -> Double? {
        guard let mainSleepMin, mainSleepMin > 0 else { return nil }
        return mainSleepMin + max(napSleepMin, 0)
    }

    /// Nights with data that a balance needs.
    public static let minimumNights: Int = MeanStretch(days: defaultWindowNights).daysNeeded

    /// Debt values oldest → newest for local fallback surfaces: the ledger as it stood on each day with sleep. A day
    /// without enough nights behind it has no value. An imported value wins verbatim for that day's output only; it
    /// never seeds or replaces the local recurrence. Rows with neither usable sleep nor an imported value have no debt
    /// observation and are omitted.
    static func debtSeries(
        series: [(day: String, totalSleepMin: Double?)],
        needHours: Double,
        importedDebtMin: [String: Double] = [:],
        window: Int = defaultWindowNights
    ) -> [(day: String, value: Double)] {
        let cap = max(window, 1)
        var recent: [(day: String, totalSleepMin: Double?)] = []
        var result: [(day: String, value: Double)] = []
        for row in series {
            let slept = (row.totalSleepMin ?? 0) > 0
            if slept {
                recent.append(row)
                if recent.count > cap { recent.removeFirst() }
            }
            if let imported = importedDebtMin[row.day] {
                result.append((row.day, imported))
            } else if slept, let debt = ledger(series: recent, needHours: needHours, window: cap, through: row.day).magnitudeMin {
                result.append((row.day, debt))
            }
        }
        return result
    }

    /// Build the ledger from a chronological `[(day, totalSleepMin?)]` series.
    ///
    /// - Parameters:
    ///   - series: per-night `(day, totalSleepMin)` rows in CHRONOLOGICAL order
    ///     (oldest → newest), exactly the order `repo.days` carries. A nil or
    ///     non-positive `totalSleepMin` marks a night with no usable data and is
    ///     SKIPPED (never zero-filled).
    ///   - needHours: personal sleep need (hours). The duration each night is measured against.
    ///   - window: how many nights of the calendar to look at, up to and with `lastDay`.
    ///   - lastDay: the day the figure is for. Without it, the newest day of `series`.
    ///
    /// For each night with data, `nextDebt = 0.55 × max(0, need + debt − slept)`.
    /// Results below ten minutes clear to zero. `SleepDebtNight.deltaMin` deliberately
    /// remains the raw `slept − base need` value used by the per-night bars.
    package static func ledger(series: [(day: String, totalSleepMin: Double?)],
                              needHours: Double,
                              window: Int = defaultWindowNights,
                              through lastDay: String? = nil) -> SleepDebtLedger {
        let needMin = max(needHours, 0.0) * 60.0
        let cap = max(window, 1)
        let days = series.map { Baselines.isoEpochDay($0.day) }
        guard let last = lastDay.flatMap({ Baselines.isoEpochDay($0) }) ?? days.compactMap({ $0 }).max() else {
            return SleepDebtLedger(balanceMin: nil, nights: [], needMin: needMin)
        }
        let first = last - cap + 1

        var nights: [SleepDebtNight] = []
        var debt = 0.0
        for (row, day) in zip(series, days) {
            guard let day, first <= day, day <= last, let slept = row.totalSleepMin, slept > 0 else { continue }
            let calculatedDebt = debtCarryFactor * max(0, needMin + debt - slept)
            debt = calculatedDebt < minimumDebtMin ? 0 : calculatedDebt
            nights.append(SleepDebtNight(day: row.day, sleptMin: slept, deltaMin: slept - needMin))
        }
        return SleepDebtLedger(balanceMin: nights.count < minimumNights ? nil : round1(-debt), nights: nights,
                               needMin: needMin, firstDay: ChargeProvenanceKeys.isoDay(fromEpochDay: first),
                               lastDay: ChargeProvenanceKeys.isoDay(fromEpochDay: last),
                               nightsWithoutData: max(0, cap - nights.count))
    }

    /// Round to 1 decimal place (the ledger is reported in whole/near-whole minutes;
    /// 1 dp keeps Σ stable without trailing float noise). Mirrors the Kotlin rounding.
    static func round1(_ v: Double) -> Double { (v * 10.0).rounded() / 10.0 }
}
