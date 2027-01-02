import Foundation

/// When a store commit rebuilds the live snapshot bundle (`GooseSnapshotStore`).
///
/// - In the foreground every commit rebuilds, behind the store's own 2 s throttle, as before.
/// - Away from the foreground (the scene inactive or in the background) a commit only marks the bundle stale. At most
///   one rebuild runs per `backgroundInterval`, and the first window starts when the scene leaves the foreground,
///   because the bundle was fresh at that moment.
/// - Coming back to the foreground rebuilds once if a commit was left stale.
/// - While a Live Activity is running, every commit rebuilds as in the foreground, so the activity is fed exactly as
///   it was before this gate existed.
///
/// The clock is passed in, so the rule is tested without waiting.
struct GooseCommitRebuildGate: Equatable, Sendable {
    enum Decision: Equatable, Sendable {
        case rebuild
        case markStale
    }

    static let backgroundInterval: Duration = .seconds(15 * 60)

    /// The scene is active. True until told otherwise: a store is built for a scene that is about to show.
    private(set) var isActive = true
    /// A commit was held back and the bundle is older than the store.
    private(set) var isStale = false
    /// Start of the current background window: the last background rebuild, or the moment the scene left the
    /// foreground.
    private(set) var windowStart: ContinuousClock.Instant?

    mutating func commit(at now: ContinuousClock.Instant, liveActivityRunning: Bool) -> Decision {
        if isActive || liveActivityRunning {
            isStale = false
            return .rebuild
        }
        if let windowStart, now < windowStart.advanced(by: Self.backgroundInterval) {
            isStale = true
            return .markStale
        }
        windowStart = now
        isStale = false
        return .rebuild
    }

    /// Records the scene's new state. True when the store must rebuild now: the scene just became active and a
    /// commit was held back.
    mutating func sceneChanged(isActive active: Bool, at now: ContinuousClock.Instant) -> Bool {
        defer { isActive = active }
        if active {
            guard !isActive, isStale else { return false }
            isStale = false
            return true
        }
        if isActive { windowStart = now }
        return false
    }
}
