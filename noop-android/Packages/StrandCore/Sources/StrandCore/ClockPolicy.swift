import Foundation
import StrandAnalytics
import WhoopProtocol

/// What to do about the strap's clock. `differenceSec` is the phone's time less the strap's: above zero the strap is
/// behind.
public enum ClockAnswer: Equatable, Sendable {
    /// The strap has not said what its clock reads. Nothing may be set on a guess.
    case notRead
    case leave
    case set(differenceSec: Int)
    /// The strap's clock could be the right one. The user is shown both times, and nothing is set until they agree.
    case askFirst(differenceSec: Int)
}

/// Pure decision: should we SET_CLOCK on this connect? Mirrors WHOOP — set only when the strap's RTC
/// has drifted beyond a small threshold (or is frozen/way off), not blindly every connect. Avoids
/// gratuitous clock resets that could introduce discontinuities in derived historical timestamps.
///
/// `answer` is the rule (STRAP-053), and every path that sets the clock asks it.
public enum ClockPolicy {
    /// Below this the clocks agree: the strap counts whole seconds, and its answer takes a moment to arrive.
    public static let differsFromSec = 2
    /// A difference above this is the user's to decide, unless the clock is lost.
    public static let isAskedAboveSec = 3_600

    /// `deviceClock` is what the strap answered, nil when it did not. `firstPaired` is when this strap was first
    /// paired (`WhoopStore.firstPaired`), nil when nobody knows. A clock that reads a time before that, or the 1970
    /// or 1971 it falls back to without power, is lost: it cannot be right, so there is nothing to ask.
    public static func answer(deviceClock: Int?, wallNow: Int, firstPaired: Int? = nil) -> ClockAnswer {
        guard let deviceClock else { return .notRead }
        let difference = wallNow - deviceClock
        if abs(difference) < differsFromSec { return .leave }
        // A pairing later than now says nothing about the strap, only about the phone.
        let isLost = deviceClock < ConnectionTrace.rtcEpochCeilingUnix
            || firstPaired.map { $0 <= wallNow && deviceClock < $0 } ?? false
        return isLost || abs(difference) <= isAskedAboveSec ? .set(differenceSec: difference)
                                                           : .askFirst(differenceSec: difference)
    }
}

extension LiveClock {
    /// By the strap's own answer: the phone's time less the strap's, nil when it has not answered. Clocks that agree leave a
    /// reading its own second, so that history, which brings the same second again, meets the same row.
    public init(answered differenceSec: Int?) {
        self.init(offset: differenceSec.map { abs($0) < ClockPolicy.differsFromSec ? 0 : $0 })
    }
}
