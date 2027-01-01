import SwiftUI

/// Tap-to-pin for a scrubber that tracks from touch-down: a tap (under 10 pt of travel) leaves the reticle where it
/// landed, a second tap within 4% of the width clears it, and a drag or a cancelled touch clears it on lift (D55 A1).
struct GooseScrubPin: Equatable {
    static let tapSlop = 10.0
    static let clearFraction = 0.04

    private var start: CGPoint?
    private var last: CGPoint?
    private(set) var pinned: CGPoint?

    mutating func moved(to location: CGPoint) {
        if start == nil { start = location }
        last = location
    }

    /// Where the reticle rests once the touch ends, or nil when it clears.
    mutating func ended(cancelled: Bool, width: Double) -> CGPoint? {
        defer {
            start = nil
            last = nil
        }
        guard !cancelled, let start, let last, hypot(last.x - start.x, last.y - start.y) < Self.tapSlop else {
            pinned = nil
            return nil
        }
        if let old = pinned, abs(old.x - last.x) / max(width, 1) < Self.clearFraction {
            pinned = nil
        } else {
            pinned = last
        }
        return pinned
    }
}
