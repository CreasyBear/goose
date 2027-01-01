import Foundation
#if canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst)
import ActivityKit
#endif

/// What the controller asks of ActivityKit, so the lifecycle below runs (and is tested) on any host. Every call fails
/// closed: a refusal is swallowed and reported as `false` or ignored, never thrown.
protocol GooseLiveActivityDriver: Sendable {
    /// `ActivityAuthorizationInfo().areActivitiesEnabled`: false when the owner turned Live Activities off, or the install
    /// has no extension (SideStore "Remove App Extensions", a refused provisioning).
    func isEnabled() async -> Bool
    /// Requests one activity, then ends any other (one left from an earlier launch); false when the system refused, in
    /// which case every activity is ended, so nothing from an earlier launch outlives a refused replacement.
    func start(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState) async -> Bool
    func update(_ state: GooseDoseActivityAttributes.ContentState) async
    /// Ends the activity, leaving it on the Lock Screen until `dismissalDate` (`.after`).
    func end(dismissalDate: Date) async
    /// Ends and removes every Goose activity now (`.immediate`).
    func endAllImmediately() async
}

/// What the app read for the Live Activity: a payload (nil when nothing is on board), or nothing at all because the
/// store could not be read (before first unlock, a newer schema). An unreadable store leaves a running activity alone.
enum GooseLiveActivityRead: Sendable, Equatable {
    case payload(GooseDoseLiveActivityBuilder.Payload?)
    case unavailable
}

/// The Dose Live Activity's lifecycle (arch §4.4), driven only by local changes the app already reacts to (a dose
/// logged, undone or checked in, a schedule or privacy change, a live refresh); no push token, no polling timer.
///
/// - a payload and no activity: start, if activities are enabled (fail closed otherwise);
/// - a new state: update; new attributes (another compound, names toggled): end now and start again, as attributes are
///   fixed for an activity's life;
/// - no payload once the curve has run to `curveEnd`: end with `.after(curveEnd)`;
/// - no payload before then (the dose was undone or deleted): end and remove now;
/// - the store unreadable: leave things as they are.
///
/// Serial and ordered: requests carry a generation the main actor mints in order; an older one than
/// the newest queued is dropped, the newest queued replaces any not yet started, and one drain applies them one at a
/// time, so driver calls never interleave (no second activity, no named activity outliving a hide-names toggle).
actor GooseLiveActivityController {
    private struct Request {
        let read: GooseLiveActivityRead
        let now: Date
        let generation: UInt64
    }

    private let driver: any GooseLiveActivityDriver
    private let privacyRequired: @Sendable () -> Bool
    /// What the running activity shows; nil when none was started by this process.
    private(set) var current: GooseDoseLiveActivityBuilder.Payload?
    /// The first sync of a launch also clears an activity an earlier launch left behind when nothing is on board.
    private var reconciled = false
    private var latestQueuedGeneration: UInt64 = 0
    private var pending: Request?
    private var isDraining = false
    private var waiters: [(generation: UInt64, continuation: CheckedContinuation<Void, Never>)] = []

    init() {
        driver = Self.systemDriver()
        privacyRequired = { !GooseDosePrefs.mayShowNames }
    }

    init(driver: any GooseLiveActivityDriver, privacyRequired: @escaping @Sendable () -> Bool = { false }) {
        self.driver = driver
        self.privacyRequired = privacyRequired
    }

    func sync(_ payload: GooseDoseLiveActivityBuilder.Payload?, now: Date, generation: UInt64? = nil) async {
        await sync(.payload(payload), now: now, generation: generation)
    }

    /// Queues `read` and returns once it, or a newer request that replaced it, has been applied. A request older than
    /// the newest queued returns at once, unapplied. Without a `generation` it is the next one.
    func sync(_ read: GooseLiveActivityRead, now: Date, generation: UInt64? = nil) async {
        let generation = generation ?? latestQueuedGeneration + 1
        guard generation > latestQueuedGeneration else { return }
        latestQueuedGeneration = generation
        pending = Request(read: read, now: now, generation: generation)
        guard !isDraining else {
            await withCheckedContinuation { waiters.append((generation, $0)) }
            return
        }
        isDraining = true
        defer { isDraining = false }
        while let next = pending {
            pending = nil
            await apply(next)
            let done = waiters.filter { $0.generation <= next.generation }
            waiters.removeAll { $0.generation <= next.generation }
            done.forEach { $0.continuation.resume() }
        }
    }

    /// True once a newer request is queued: the rest of this one is skipped (what it already did stays recorded).
    private func superseded(_ request: Request) -> Bool { latestQueuedGeneration != request.generation }

    private func apply(_ request: Request) async {
        // An unreadable store decides nothing, so it must not use up the launch's reconciliation.
        guard case .payload(let read) = request.read else {
            // A failed read cannot keep a named activity after the privacy switch,
            // including a leftover from a previous process.
            if privacyRequired(), !reconciled || current?.attributes.compoundId.isEmpty == false {
                current = nil
                await driver.endAllImmediately()
                reconciled = true
            }
            return
        }
        let payload = privacyRequired() ? read?.presented(hidden: true, isStale: false) : read
        // `reconciled` is set only where this read actually cleared or replaced whatever an earlier launch left: a read
        // superseded before it acted leaves the launch's reconciliation to the next one.
        guard let payload else {
            if let current {
                self.current = nil
                if request.now >= current.state.curveEnd {
                    await driver.end(dismissalDate: current.state.curveEnd)
                } else {
                    await driver.endAllImmediately()
                }
            } else if !reconciled {
                await driver.endAllImmediately()
            }
            reconciled = true
            return
        }
        if let current {
            if current.attributes == payload.attributes {
                if current.state != payload.state {
                    await driver.update(payload.state)
                    self.current = payload
                }
                reconciled = true
                return
            }
            self.current = nil
            await driver.endAllImmediately()
            reconciled = true
        }
        guard !superseded(request) else { return }
        guard await driver.isEnabled() else {
            // Live Activities are off, yet an earlier launch may have left a named activity behind: the launch's first
            // read clears it once (nothing to end is a no-op), then a disabled driver gets no calls.
            if !reconciled { await driver.endAllImmediately() }
            reconciled = true
            return
        }
        guard !superseded(request) else { return }
        // Granted, the driver ends every other activity; refused, it ends them all: either way the
        // leftover is gone.
        let permitted = privacyRequired() ? payload.presented(hidden: true, isStale: false) : payload
        if await driver.start(permitted.attributes, permitted.state) { current = permitted }
        reconciled = true
    }

    /// ActivityKit on iOS; a driver that is never enabled everywhere else (macOS, Mac Catalyst, unit tests).
    static func systemDriver() -> any GooseLiveActivityDriver {
        #if canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst)
        ActivityKitLiveActivityDriver()
        #else
        UnavailableLiveActivityDriver()
        #endif
    }
}

/// No ActivityKit on this platform: never enabled, so the controller never starts anything.
struct UnavailableLiveActivityDriver: GooseLiveActivityDriver {
    func isEnabled() async -> Bool { false }
    func start(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState) async -> Bool { false }
    func update(_ state: GooseDoseActivityAttributes.ContentState) async {}
    func end(dismissalDate: Date) async {}
    func endAllImmediately() async {}
}

#if canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst)
/// Local-only ActivityKit (`pushType: nil`): the content's stale date is `curveEnd`, so the renderer switches to
/// "Cleared" on its own if the app is not running when the curve ends. Every refusal is swallowed: a free Apple ID or an
/// extension-stripped SideStore install just has no Live Activity.
struct ActivityKitLiveActivityDriver: GooseLiveActivityDriver {
    func isEnabled() async -> Bool { ActivityAuthorizationInfo().areActivitiesEnabled }

    /// Requests the new activity first, then ends every other one, so there is never a moment with none. A refusal
    /// ends every activity instead: one left by an earlier launch may show what the request no longer may (a name the
    /// owner has since hidden), and nothing is better than that.
    func start(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState) async -> Bool {
        guard ActivityAuthorizationInfo().areActivitiesEnabled, state.isWithinPayloadBudget,
              state.belongsTo(.group),
              attributes.compoundId.isEmpty || GooseDosePrefs.mayShowNames else {
            await endAllImmediately()
            return false
        }
        let started: Activity<GooseDoseActivityAttributes>
        do {
            started = try Activity.request(attributes: attributes, content: ActivityContent(state: state, staleDate: state.curveEnd),
                                           pushType: nil)
        } catch {
            await endAllImmediately()
            return false
        }
        for activity in Activity<GooseDoseActivityAttributes>.activities where activity.id != started.id {
            await activity.end(nil, dismissalPolicy: .immediate)
        }
        return true
    }

    /// Skips a state over `GooseDoseActivityAttributes.maxContentStateBytes` (the builder already fits it).
    func update(_ state: GooseDoseActivityAttributes.ContentState) async {
        guard state.isWithinPayloadBudget else { return }
        for activity in Activity<GooseDoseActivityAttributes>.activities {
            if !state.belongsTo(.group) || (!activity.attributes.compoundId.isEmpty && !GooseDosePrefs.mayShowNames) {
                await activity.end(nil, dismissalPolicy: .immediate)
                continue
            }
            await activity.update(ActivityContent(state: state, staleDate: state.curveEnd))
        }
    }

    func end(dismissalDate: Date) async {
        for activity in Activity<GooseDoseActivityAttributes>.activities {
            await activity.end(nil, dismissalPolicy: .after(dismissalDate))
        }
    }

    func endAllImmediately() async {
        for activity in Activity<GooseDoseActivityAttributes>.activities {
            await activity.end(nil, dismissalPolicy: .immediate)
        }
    }
}
#endif
