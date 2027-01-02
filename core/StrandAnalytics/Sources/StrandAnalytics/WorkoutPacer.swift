import Foundation

/// A goal-time comparison against measured distance and active time, never an estimate from heart rate.
struct WorkoutPacer: Codable, Equatable, Sendable {
    let meters: Double
    let seconds: Double
    var isValid: Bool { meters.isFinite && (100...200000).contains(meters) && seconds.isFinite && (60...86400).contains(seconds) }

    init(meters: Double, seconds: Double) { self.meters = meters; self.seconds = seconds }

    /// Positive means ahead. Unknown route movement invalidates the comparison, including after a gap.
    func aheadSeconds(distanceM: Double, activeSeconds: Double, fresh: Bool, uninterrupted: Bool) -> Double? {
        guard isValid, fresh, uninterrupted, distanceM.isFinite, distanceM >= 0,
              activeSeconds.isFinite, activeSeconds >= 5 else { return nil }
        return min(distanceM, meters) / meters * seconds - activeSeconds
    }
}
