import Foundation
import StrandAnalytics

/// When the wearer went to bed on the nights before, for the usual bedtime (`GooseBedtime`).
public enum CoreBedtime {
    /// The usual one is made from this many nights at most.
    public static let nights = 14
    /// And from this many at least. Fewer say nothing about what is usual.
    public static let nightsNeeded = MeanStretch.byStrap(days: nights).daysNeeded
    /// The nights are looked for in these many days before, first in the shorter stretch.
    private static let stretches = [28, CoreRead.habitualMidsleepWindowDays]

    /// When the last `nights` nights began, up to the one the wearer woke from on `day`, the newest first. A night nobody recorded is
    /// left out, so they can go back further than two weeks. Which sleep is the night is `CoreRead.projectedSleep`'s to say.
    /// Throws when they could not be read.
    public static func starts(through day: String, reader: StoreReader) async throws -> [Int64] {
        var starts: [Int64] = []
        for days in stretches where starts.count < nights {
            starts = try await CoreRead.projectedSleep(from: HealthspanWindow.dayKey(day, plus: 1 - days), to: day, reader: reader)
                .sorted { $0.key > $1.key }
                .compactMap { $0.value.nightRef.map { Int64($0.groupStartTs) } }
        }
        return Array(starts.prefix(nights))
    }

    /// The middle of these times on the clock, in seconds after midnight. Around midnight too: of 23:30 and 00:30 it is 00:00. Nil for
    /// fewer than `nightsNeeded`, and for times all around the clock, which have no middle.
    public static func usual(_ secondsOfDay: [Int64]) -> Int64? {
        guard secondsOfDay.count >= nightsNeeded else { return nil }
        return SleepStageTotals.circularMeanSec(secondsOfDay.map(Int.init)).map(Int64.init)
    }
}
