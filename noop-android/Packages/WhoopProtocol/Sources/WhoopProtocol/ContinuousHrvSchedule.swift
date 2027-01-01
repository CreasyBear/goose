import Foundation

/// #927: the "overnight only" schedule for Continuous HRV capture. When the user opts in, the dense
/// R10/R11 + TOGGLE realtime R-R stream that continuous capture holds armed 24/7 is armed only inside a
/// nightly window, roughly halving the battery cost (overnight is where the HRV/recovery/sleep value is;
/// daytime Stress just gets sparser readings, since Stress reads this realtime R-R stream).
///
/// Pure + value-typed so the predicate is unit-testable (ContinuousHrvScheduleTests).
package struct ContinuousHrvSchedule: Sendable {
    /// The reused quiet-hours window keys (written by NotificationSettingsStore) and their defaults (22:00 / 07:00).
    package static let quietStartKey = "notif.quietStartMinutes"
    package static let quietEndKey = "notif.quietEndMinutes"
    package static let defaultStartMinutes = 22 * 60
    package static let defaultEndMinutes = 7 * 60

    /// Wrap-aware membership: is `minuteOfDay` inside `[startMin, endMin)`, where the window may cross
    /// midnight?
    package static func windowContains(_ minuteOfDay: Int, startMin: Int, endMin: Int) -> Bool {
        if startMin <= endMin { return minuteOfDay >= startMin && minuteOfDay < endMin }
        return minuteOfDay >= startMin || minuteOfDay < endMin
    }

    /// The composed want: should the continuous-capture stream be held open at local wall-clock minute
    /// `minuteOfDay`? False when the feature is off; true 24/7 in ALWAYS mode (overnightOnly false);
    /// window-gated in OVERNIGHT mode.
    package static func streamWanted(continuousHrv: Bool, overnightOnly: Bool,
                                    minuteOfDay: Int, startMin: Int, endMin: Int) -> Bool {
        guard continuousHrv else { return false }
        guard overnightOnly else { return true }
        return windowContains(minuteOfDay, startMin: startMin, endMin: endMin)
    }
}
