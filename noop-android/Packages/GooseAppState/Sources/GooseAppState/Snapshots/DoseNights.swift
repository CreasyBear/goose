import Foundation
import GooseBiohack

/// Which nights of a compound's window are with it, which are without, and which are a gap: the one answer for its page.
///
/// A night is filed under the day it ended on. It is with the compound when a dose of it was taken on the day before, by the clock
/// where the dose was taken and whatever its amount. A night that the strap did not score is a gap, with a dose or without one,
/// because it has nothing to compare. The night of a rest or sick day is a gap as well, scored or not, and `Count.leftOut` says how
/// many of the gaps those are. So the three always add up to the window. A page asks for the whole window and leaves no night
/// out, or it calls a scored night a gap.
public enum DoseNights {
    public static let windowDays = 90

    public struct Count: Codable, Sendable, Hashable {
        public let metricKey: String
        public let with: Int
        public let without: Int
        public let gaps: Int
        /// How many of the gaps are rest or sick days (`CoreRead.daysLeftOut`).
        public let leftOut: Int
    }

    /// The nights that ended on the `days` days up to `end`, in order.
    public static func window(endingOn end: PkLocalDate, days: Int = windowDays) -> [PkLocalDate] {
        (0..<max(0, days)).map { end.plusDays(Int64($0 + 1 - days)) }
    }

    /// `DoseDetailInputs.doseTaken` for the nights of `window`. `doseDays` are the 04:00 days on which the compound was taken. The
    /// rest and sick days are not its business: `DoseDetailInputs.series` takes them out.
    public static func taken(doseDays: some Sequence<PkLocalDate>, window: [PkLocalDate], isScored: (PkLocalDate) -> Bool) -> [Bool?] {
        let after = Set(doseDays.map(DoseDueSlots.nightDay(afterDoseOn:)))
        return window.map { isScored($0) ? after.contains($0) : nil }
    }
}

public extension DoseDetailInputs {
    /// The nights of rest and sick days, as indexes into the window. The counts and the list of nights both ask this.
    internal var nightsLeftOut: Set<Int> {
        guard !daysLeftOut.isEmpty, let start = PkLocalDate(iso: startDayIso) else { return [] }
        return Set(daysLeftOut.compactMap { iso in PkLocalDate(iso: iso).map { Int($0.epochDay - start.epochDay) } })
            .intersection(doseTaken.indices)
    }

    /// Each outcome's nights with the compound and without it, in order. A night with no value, with nothing known about the
    /// dose, or of a rest or sick day is in neither. None at all when those days could not be read.
    var series: [InterferometerTabSeries] {
        guard !daysLeftOutUnread else { return [] }
        let leftOut = nightsLeftOut
        return outcomes.map { outcome in
            var with: [Float] = [], without: [Float] = [], chrono: [ChronoSample] = []
            for k in 0..<min(doseTaken.count, outcome.values.count) where !leftOut.contains(k) {
                guard let value = finiteOrNil(outcome.values[k]) else { continue }
                chrono.append(ChronoSample(Int64(k), Float(value)))
                switch doseTaken[k] {
                case true?: with.append(Float(value))
                case false?: without.append(Float(value))
                case nil: break
                }
            }
            return InterferometerTabSeries(metricKey: outcome.key, withSamples: with, withoutSamples: without, polarity: outcome.polarity,
                                           chronologicalSeries: chrono)
        }
    }

    /// The three numbers of each outcome, for "6 with · 79 without · 5 gaps", and how many of the gaps are rest or sick days.
    /// Empty when those days could not be read: `daysLeftOutUnread` says so.
    var nightCounts: [DoseNights.Count] {
        let leftOut = nightsLeftOut.count
        return series.map {
            DoseNights.Count(metricKey: $0.metricKey, with: $0.withSamples.count, without: $0.withoutSamples.count,
                             gaps: doseTaken.count - $0.withSamples.count - $0.withoutSamples.count, leftOut: leftOut)
        }
    }
}
