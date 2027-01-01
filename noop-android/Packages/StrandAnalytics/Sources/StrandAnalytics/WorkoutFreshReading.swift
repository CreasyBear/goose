import Foundation

/// `LiveReading`'s limit for any other value of a workout, such as pace. A paused workout has none.
enum WorkoutFreshReading {
    static func resolve(_ value: Double?, observedAt: Double?, now: Double, paused: Bool,
                               maxAge: Double = LiveReading.maxAge) -> Double? {
        guard !paused, let value, value.isFinite, let observedAt, observedAt.isFinite, now.isFinite,
              now >= observedAt, now - observedAt <= maxAge else { return nil }
        return value
    }
}
