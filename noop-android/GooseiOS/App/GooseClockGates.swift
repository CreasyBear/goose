import Foundation
import GooseBiohack
import SwiftUI

// When the shell's clocks may tick. Every `TimelineView`, periodic clock and repeating animation reads these gates, so
// nothing redraws where nobody can see it. Each rule is a pure function, tested without a view.

/// Which doors `RootTabView` keeps mounted and which one is lit. A door stays mounted once visited, so its scroll
/// position and navigation path survive a trip to another door; only the lit door is active, and only an active door's
/// clocks tick.
enum GooseDoorActivity {
    static func isActive<Door: Equatable>(_ door: Door, selected: Door) -> Bool {
        door == selected
    }
}

/// How often the open Pocket Pond steps its world. The engine's 200 ms tick normally; 1 Hz under Low Power Mode, so the
/// world still lives, only slower. Nil while the Pond must not tick at all: the scene is not active, or Reduce Motion
/// holds the goose where it stands. A closed Pond has no task, so it never ticks.
enum GoosePondTickRate {
    static let lowPowerPeriodMs: Int64 = 1_000

    static func periodMs(running: Bool, lowPower: Bool) -> Int64? {
        guard running else { return nil }
        return lowPower ? lowPowerPeriodMs : GoosePondWorldEngine.worldTickPeriodMs
    }
}

/// The redraws of an undo countdown (`DueStackRow`): one just past each whole second before `end`, so the `m:ss` text
/// changes on time, one just past `end` itself, so the row redraws without its undo, and then none. Not `running`
/// (behind another door), it draws once and waits; lit again, the schedule is rebuilt from that moment.
///
/// One clock: the row reads what is left with `remainingMs(at:)` at the redraw's own date, so the last redraw always
/// reads the deadline passed, however early or late it fires and whatever the wall clock does meanwhile. The monotonic
/// deadline is turned into `end` once, when the schedule is built.
struct GooseCountdownSchedule: TimelineSchedule, Equatable {
    /// Entries land this far past each boundary, so the countdown read at the entry already shows the new second, and
    /// the last one sees the deadline passed.
    static let boundaryLead = 0.05

    let end: Date
    let running: Bool

    init(end: Date, running: Bool) {
        self.end = end
        self.running = running
    }

    /// The wall-clock end of a deadline on the monotonic `SheetSpec.uptimeMs` clock, to the millisecond.
    init(deadlineUptimeMs: Int64, nowUptimeMs: Int64, now: Date, running: Bool) {
        self.init(end: now.addingTimeInterval(Double(deadlineUptimeMs - nowUptimeMs) / 1_000), running: running)
    }

    func entries(from startDate: Date, mode: TimelineScheduleMode) -> Entries { Entries(schedule: self, upcoming: startDate) }

    struct Entries: Sequence, IteratorProtocol {
        let schedule: GooseCountdownSchedule
        var upcoming: Date?

        mutating func next() -> Date? {
            guard let current = upcoming else { return nil }
            upcoming = schedule.change(after: current)
            return current
        }
    }

    /// What is left at a redraw's `date`, in milliseconds, never below zero.
    func remainingMs(at date: Date) -> Int64 {
        let left = end.timeIntervalSince(date) * 1_000
        return left > 0 ? Int64(left.rounded()) : 0
    }

    /// The first redraw after `date`; nil once the deadline has passed, or while not running.
    func change(after date: Date) -> Date? {
        guard running else { return nil }
        // Boundaries sit at `end - k` seconds (k = 0, 1, 2…); the next is the largest k whose entry still lies ahead.
        let ahead = end.timeIntervalSince(date) + Self.boundaryLead - 1e-4
        guard ahead > 0 else { return nil }
        let k = (ahead.rounded(.up) - 1).rounded()
        return end.addingTimeInterval(Self.boundaryLead - k)
    }
}

private struct GooseDoorIsActiveKey: EnvironmentKey {
    static let defaultValue = true
}

private struct GooseLowPowerModeKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    /// False under a door that is mounted but not lit (`GooseDoorActivity`): its clocks stop until the door is lit
    /// again. True everywhere outside the doors (the arrival, Setup, the shell's own sheets).
    var gooseDoorIsActive: Bool {
        get { self[GooseDoorIsActiveKey.self] }
        set { self[GooseDoorIsActiveKey.self] = newValue }
    }

    /// The phone is in Low Power Mode (`ProcessInfo.isLowPowerModeEnabled`), kept current by `RootTabView` from
    /// `NSProcessInfoPowerStateDidChange`. The twin rests on its slowest cadence and the Pond ticks at 1 Hz meanwhile.
    var gooseLowPowerMode: Bool {
        get { self[GooseLowPowerModeKey.self] }
        set { self[GooseLowPowerModeKey.self] = newValue }
    }
}
