import Foundation
import GooseBiohack

public extension DoseNights {
    /// One night of the window, as a page draws it.
    struct Night: Codable, Sendable, Hashable {
        public enum Kind: String, Codable, Sendable {
            case with, without
            /// The strap did not score it, so there is nothing to compare.
            case gap
            /// A gap for another reason: the night of a rest or sick day, scored or not.
            case leftOut
        }

        /// The day it ended on.
        public let dayIso: String
        public let kind: Kind
        /// What the strap said of it, by outcome. An outcome it said nothing of is not in here, and there the night is a gap. A night
        /// that is in no comparison has none.
        public let values: [String: Float]
    }
}

public extension DoseDetailInputs {
    /// Every night of the window, in order, so that no page decides which are with the compound. It is read off `series`, which is what
    /// the statistics and `nightCounts` rest on, so a dot can never be a night they left out. Empty when the rest and sick days could
    /// not be read, as the counts are: `daysLeftOutUnread` says so.
    var nights: [DoseNights.Night] {
        guard !daysLeftOutUnread, let start = PkLocalDate(iso: startDayIso) else { return [] }
        let leftOut = nightsLeftOut
        var values = [[String: Float]](repeating: [:], count: doseTaken.count)
        for outcome in series {
            // `series` keeps the value of a night nobody knows the dose of, for the trend over time. It is on neither side.
            for sample in outcome.chronologicalSeries where doseTaken[Int(sample.key)] != nil {
                values[Int(sample.key)][outcome.metricKey] = sample.value
            }
        }
        return values.indices.map { k in
            let kind: DoseNights.Night.Kind = leftOut.contains(k) ? .leftOut
                : values[k].isEmpty ? .gap : doseTaken[k] == true ? .with : .without
            return DoseNights.Night(dayIso: start.plusDays(Int64(k)).description, kind: kind, values: values[k])
        }
    }
}
