import Foundation
import StrandCore

/// Per-session clock binding for `NoopCore` (`DC-OWN-2923`, `DC-DUR-555..558`).
///
/// Process-wide mutable clock overrides (`source`, `withFixed`, `setForTesting`, `reset`) are removed. Each
/// session owns an immutable `GooseClock` whose `snapshot()` captures `(instant, zone, source, sessionRevision, mode)`
/// once per read, while commit observation (`commitInstant()`) and monotonic deadlines (`DeadlineClock` /
/// `monotonicInstant()`) stay independent of pinned sample time.
struct CoreClock: Sendable {
    let clock: GooseClock
    let deadlines: any DeadlineClock

    init(clock: GooseClock) {
        self.clock = clock
        self.deadlines = SystemDeadlineClock()
    }

    init(clock: GooseClock, deadlines: any DeadlineClock) {
        self.clock = clock
        self.deadlines = deadlines
    }

    func snapshot() -> GooseClock.Snapshot {
        clock.snapshot()
    }

    func commitInstant() -> Date {
        clock.commitInstant()
    }

    func monotonicInstant() -> ContinuousClock.Instant {
        clock.monotonicInstant()
    }

    func nowNanos() -> UInt64 {
        deadlines.nowNanos()
    }
}
