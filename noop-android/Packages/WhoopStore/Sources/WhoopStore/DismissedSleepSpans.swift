import Foundation

/// The hours of deleted sleeps, and which sleep touches them (#65/#68). A deletion is a row of `dismissedSleep`; an older
/// one can also stand in a settings list as `"start:end"`. `CoreSleepActions` in StrandCore decides when a deletion leaves
/// a marker, over which hours, and when one is lifted.
package enum DismissedSleepSpans {

    /// The canonical token for a dismissed window. `startTs` is the deleted session's immutable detected
    /// key; `endTs` is the night's span, so the engine's overlap test still matches when a re-detected
    /// onset drifts second-to-second.
    package static func token(startTs: Int, endTs: Int) -> String { "\(startTs):\(endTs)" }

    /// Parse a stored token list into `(start, end)` windows for the engine's re-detection guard.
    /// Malformed / non-positive-width entries are dropped so a corrupt value can never hide everything
    /// (mirrors `WorkoutSource`'s parser). Order is preserved.
    package static func windows(from tokens: [String]) -> [(start: Int, end: Int)] {
        tokens.compactMap { s in
            let parts = s.split(separator: ":")
            guard parts.count == 2, let a = Int(parts[0]), let b = Int(parts[1]), b > a else { return nil }
            return (a, b)
        }
    }

    /// Remove the token for `(startTs, endTs)` from `tokens`, returning the new list. This is the undo
    /// and "allow re-detection" escape hatch. Removes EVERY matching copy.
    package static func removing(startTs: Int, endTs: Int, from tokens: [String]) -> [String] {
        let t = token(startTs: startTs, endTs: endTs)
        return tokens.filter { $0 != t }
    }

    /// True when `[sessionStart, sessionEnd)` time-overlaps ANY dismissed window: the engine's
    /// re-detection guard predicate. Overlap (not exact startTs) because a re-detected onset drifts as
    /// more raw data arrives. Uses the same half-open `<` test the engine and the Android twin use.
    package static func isSuppressed(sessionStart: Int, sessionEnd: Int,
                                    windows: [(start: Int, end: Int)]) -> Bool {
        windows.contains { sessionStart < $0.end && $0.start < sessionEnd }
    }
}
