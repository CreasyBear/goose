import Foundation

/// Whether the strap is handing over its history. Scoring waits for it, however long it takes (strap-47).
///
/// A pass and a block of history share one actor here, and on Android one lock for everything that writes. A pass in the
/// middle of a sync keeps a block waiting for longer than the app waits for its answer. The strap is then told nothing
/// and stops. Such a pass would gain nothing either: the strap sends its oldest records first, so last night comes last.
///
/// **When it is over.** The app ends a sync when the strap has sent everything, when the link goes, when the user stops
/// it, and after 60 seconds of silence. A long handover is a chain of such syncs: after each one the app reads what is
/// left, on an MG makes a new link, and begins the next. So it is over `betweenSyncs` after an end that no new sync
/// followed. That holds for two minutes of records and for tens of thousands of pages alike, and no other limit does.
/// A next sync that comes later still finds a pass that gives way (`AnalysisRuns.strapBegan`).
final class OffloadWatch: @unchecked Sendable {
    /// How long the next sync of a chain may take to begin.
    static let betweenSyncs: TimeInterval = 30
    /// A sync that nobody ends is over after this much silence. It is longer than the app's own 60 seconds.
    static let silence: TimeInterval = 90

    private let clock: @Sendable () -> TimeInterval
    private let lock = NSLock()
    private var isOpen = false
    /// The moment from which on it is over, by a clock that nobody can set.
    private var over: TimeInterval = 0

    init(clock: @escaping @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
        self.clock = clock
    }

    func began() { lock.withLock { isOpen = true; over = clock() + Self.silence } }

    /// Another frame of the sync.
    func heard() { lock.withLock { if isOpen { over = clock() + Self.silence } } }

    func ended() { lock.withLock { isOpen = false; over = min(over, clock() + Self.betweenSyncs) } }

    var isRunning: Bool { lock.withLock { clock() < over } }
}
