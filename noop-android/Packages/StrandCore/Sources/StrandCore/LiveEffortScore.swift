import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Today's in-progress Effort, as every Today surface must read it. It counts the hours that the stored strain of the day counts
/// (`DayActivityWorker`): those of `GooseDay`, so at 03:59 it is the figure that stands from 04:00 on.
package enum LiveEffortScore: Sendable {
    package static let hrLimit = 200_000

    /// From 04:00 to now.
    package static func window(now: Date) -> (from: Int, to: Int) {
        let to = Int(floor(now.timeIntervalSince1970))
        return (GooseDay(of: to).span.map { min($0.lowerBound, to) } ?? to, to)
    }

    /// nil without a maximum or a resting heart rate, as for any day.
    package static func score(hr: [HRSample], workoutRows: [WorkoutRow],
                             maxHR: Double?, restingHr: Double?) -> Double? {
        StrainScorer.strain(hr, maxHR: maxHR, restingHR: restingHr,
                            lowIntensity: .countedIn(DailyAnalysis.effortWorkoutSpans(workoutRows)))
    }
}
