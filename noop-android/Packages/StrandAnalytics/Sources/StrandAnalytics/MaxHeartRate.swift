// MaxHeartRate.swift — the wearer's maximum heart rate, decided in one place (#2438 step 0).
//
// Effort, workout scores, heart-rate zones, workout energy, the healthspan age and the coach all need
// the same number. It used to be written out by hand at every caller ("manual setting, else Tanaka from
// age"), in Double and Int forms that rounded differently, and two such copies had already dropped the
// manual setting (#2460). `Tools/test_max_heart_rate_resolver.py` fails when a caller resolves it by
// itself again.
//
// The rule, in order:
//   1. A manual setting wins, as entered.
//   2. Otherwise the measured level, when it lies above the age formula: the highest heart rate held for
//      five consecutive samples (`StrainScorer.sustainedPeak`) in a workout on at least two different days
//      of the 90 before the day. A day's peak more than 25 bpm above the formula is treated as an artefact.
//      After a quiet stretch the last confirmed level stays and falls only with the formula's age slope.
//   3. Otherwise Gellish et al. (2007), 192 − 0.007 × age², the formula WHOOP starts from.
//   4. Without a setting and without an age there is none (`.missing`). No number stands in for it, so strain and
//      zones are not given. A measured level alone is not one: it is a lower bound, and without the formula under it
//      a wearer who only walks would have a maximum of 120.
// Every value is a whole bpm, so a day and the workouts inside it read the same number.
//
// A measured peak is a lower bound of the true maximum (the heart cannot beat above it, artefacts aside),
// so the level only ever raises the value above the formula. Nothing observable in everyday data can
// prove a maximum below the formula; a wearer whose maximum is lower enters it.
//
// `RestingHeartRate`, the other end of the heart-rate reserve, is decided at the end of this file.
//
// Modelled on bartmuskala's `StrainScorer.effortHRmax` (bartmuskala/noop, refactor/effort-hrmax-resolver).

import Foundation

public enum MaxHeartRate {

    /// Where the value came from, in the vocabulary of the `effort calib` diagnostic line.
    public enum Source: String, Sendable, Equatable {
        /// The wearer's own setting, used as the exact bpm entered.
        case override
        /// The level held in workouts on two days, above the formula.
        case measured
        /// The age formula (Gellish 2007).
        case gellish
        /// Neither a setting nor an age: there is no maximum heart rate, whatever was measured.
        case missing
    }

    public struct Resolved: Sendable, Equatable {
        /// The maximum heart rate in whole bpm. nil only for `.missing`.
        public let bpm: Double?
        public let source: Source

        /// No maximum heart rate at all.
        public static let missing = Resolved(bpm: nil, source: .missing)

        /// The value as an integer, for a signature, a wire or a store that keeps "none" as 0, as the profile's
        /// `hrMaxOverride` does. 0 means there is no maximum; it is never a heart rate to score with.
        package var wholeBpm: Int { bpm.map { Int($0.rounded()) } ?? 0 }
    }

    /// A measured level and the last day a window of peaks confirmed it.
    package struct Level: Sendable, Equatable {
        package let bpm: Double
        let confirmedOn: String
        package init(bpm: Double, confirmedOn: String) { self.bpm = bpm; self.confirmedOn = confirmedOn }

        /// "191|2026-10-20": the form the daily pass hands to the profile readers.
        package var stored: String { "\(Int(bpm.rounded()))|\(confirmedOn)" }

        package init?(stored: String?) {
            guard let parts = stored?.split(separator: "|"), parts.count == 2,
                  let bpm = Double(parts[0]), bpm > 0 else { return nil }
            self.init(bpm: bpm, confirmedOn: String(parts[1]))
        }
    }

    /// Where the daily pass stores today's measured level (`Level.stored`) for the readers outside the
    /// pass: the profile, the zones, the coach, the settings row. Removed when no level is confirmed.
    package static let measuredLevelKey = "noopai:maxHeartRateMeasured"

    /// Days before a day whose peaks can confirm a level.
    static let windowDays = 90
    /// Different days a level must be reached on.
    static let confirmingDays = 2
    /// A day's peak further above the formula than this counts as an artefact, not a level.
    static let plausibleAboveFormulaBpm = 25.0

    /// Gellish et al. (2007): 192 − 0.007 × age², rounded to a whole bpm. nil without an age.
    package static func gellish(age: Double) -> Double? {
        guard age > 0 else { return nil }
        return (192.0 - 0.007 * age * age).rounded()
    }

    /// Resolve from a manual setting in bpm (nil when unset), the age in years (0 or less when unknown)
    /// and the measured level in force (nil when none is confirmed).
    package static func resolve(override manual: Double?, age: Double, measured: Double? = nil) -> Resolved {
        if let manual { return Resolved(bpm: manual.rounded(), source: .override) }
        guard let formula = gellish(age: age) else { return .missing }
        if let measured, measured >= formula { return Resolved(bpm: measured.rounded(), source: .measured) }
        return Resolved(bpm: formula, source: .gellish)
    }

    /// The stored-setting form: the profile keeps "no setting" as 0, never as nil.
    package static func resolve(overrideBpm: Int, age: Double, measured: Double? = nil) -> Resolved {
        resolve(override: overrideBpm > 0 ? Double(overrideBpm) : nil, age: age, measured: measured)
    }

    /// The measured level in force on each of `days` ("yyyy-MM-dd"), from each day's workout peak.
    ///
    /// A day reads only the peaks of the days BEFORE it, so its own workouts, which are detected against
    /// its value, cannot move that value. Days without a confirmed level are absent from the result.
    /// `age` sets the plausibility bound and the slope the level falls by after a quiet stretch. Without an age
    /// neither can be told, and there is no level.
    package static func measuredLevels(days: [String], peaks: [String: Double], age: Double) -> [String: Level] {
        guard let lastDay = days.max(), let formula = gellish(age: age) else { return [:] }
        let plausible = peaks.filter { $0.value > 0 && $0.value <= formula + plausibleAboveFormulaBpm }
        guard let firstPeakDay = plausible.keys.min(), firstPeakDay < lastDay else { return [:] }
        let wanted = Set(days)
        // Gellish falls by 0.014 × age bpm per year at this age; a carried level falls by it from the day it
        // was last reached.
        let slopePerDay = 0.014 * age / 365.25
        var index: [String: Int] = [:]
        var carried: (level: Double, on: String)?
        func decayed(_ c: (level: Double, on: String), at i: Int) -> Double {
            c.level - slopePerDay * Double(i - (index[c.on] ?? i))
        }
        var out: [String: Level] = [:]
        var day = firstPeakDay
        var i = 0
        while day <= lastDay {
            index[day] = i
            let from = HealthspanWindow.dayKey(day, plus: -windowDays)
            let inWindow = plausible.filter { $0.key >= from && $0.key < day }
            let values = inWindow.values.sorted(by: >)
            if values.count >= confirmingDays {
                let level = values[confirmingDays - 1]
                // The later of the days that reached the level is when it was last confirmed.
                let on = inWindow.filter { $0.value >= level }.keys.max() ?? day
                if level >= (carried.map { decayed($0, at: i) } ?? 0) { carried = (level, on) }
            }
            if let c = carried, wanted.contains(day) {
                out[day] = Level(bpm: decayed(c, at: i), confirmedOn: c.on)
            }
            day = HealthspanWindow.dayKey(day, plus: 1)
            i += 1
        }
        return out
    }
}

// MARK: - The resting end

/// The resting heart rate a day is scored with, and the nights it was measured on. Decided here and nowhere else.
///
/// The rule, in order:
///   1. The night that ended on the day.
///   2. Otherwise the wearer's own nights around it (`around`), and the source says so.
///   3. Otherwise none. There is no default: without a measured night a day has no strain.
///
/// Invariant: `bpm` is above 0 and was measured on this wearer; `nights` is at least 1.
public struct RestingHeartRate: Equatable, Sendable, Codable {
    public enum Source: String, Codable, Sendable {
        /// The night that ended on the day itself.
        case night
        /// The day has no reading of its own, so the wearer's nights around it stand in.
        case nightsAround
    }

    public let bpm: Double
    public let source: Source
    /// How many nights it rests on, and the first and the last of them ("yyyy-MM-dd").
    public let nights: Int
    public let firstNight: String, lastNight: String

    public init(bpm: Double, source: Source, nights: Int, firstNight: String, lastNight: String) {
        self.bpm = bpm; self.source = source; self.nights = nights
        self.firstNight = firstNight; self.lastNight = lastNight
    }

    /// Days either side of a day that are asked first, then second.
    package static let weekRadius = 3, monthRadius = 30

    /// The rate `day` is scored with. `nights` holds a measured rate per day, `appleWatch` the Apple Watch's.
    package static func forDay(_ day: String, nights: [String: Double],
                              appleWatch: [String: Double] = [:]) -> RestingHeartRate? {
        if let own = measured(nights[day]) {
            return RestingHeartRate(bpm: own, source: .night, nights: 1, firstNight: day, lastNight: day)
        }
        return around(day, nights: nights, appleWatch: appleWatch)
    }

    /// The median of the nights within `weekRadius` of `day`, `day` included; else of the Apple Watch's days there
    /// (a year without the band is better described by the watch of that week than by a band of another year); else
    /// of the nights within `monthRadius`; else of every night given. nil without one. Training load prices every
    /// session with it: the body of that week, not of one night.
    public static func around(_ day: String, nights: [String: Double],
                              appleWatch: [String: Double] = [:]) -> RestingHeartRate? {
        func median(_ rates: [String: Double], within radius: Int?) -> RestingHeartRate? {
            let days = radius.map { radius in (-radius...radius).map { WeeklyDigestEngine.addDays(day, $0) } }
                ?? rates.keys.sorted()
            let used = days.compactMap { key in measured(rates[key]).map { (day: key, bpm: $0) } }
            guard let first = used.first, let last = used.last else { return nil }
            return RestingHeartRate(bpm: HRVAnalyzer.median(used.map(\.bpm)), source: .nightsAround,
                                    nights: used.count, firstNight: first.day, lastNight: last.day)
        }
        return median(nights, within: weekRadius) ?? median(appleWatch, within: weekRadius)
            ?? median(nights, within: monthRadius) ?? median(nights, within: nil)
    }

    private static func measured(_ rate: Double?) -> Double? { rate.flatMap { $0.isFinite && $0 > 0 ? $0 : nil } }
}
