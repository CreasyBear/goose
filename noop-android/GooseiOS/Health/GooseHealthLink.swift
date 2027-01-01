import Foundation
import struct StrandCore.GooseClock

/// Owns Apple's explicit connect action and launches one bounded read pass at a time.
@MainActor
final class GooseHealthLink {
    enum Connection: Equatable, Sendable {
        case ready, notRequested, denied, importFile, unavailable, failed
    }

    private let authorize: @MainActor () async -> Connection
    private let restore: @MainActor () async -> Connection
    private let hydrate: @MainActor (ClosedRange<Date>, Calendar) async -> Bool
    private let capture: @MainActor () -> (Date, Calendar)
    private let flushWrites: @MainActor () async -> Void
    private var pauseBridge: ((Bool) -> Void)?
    var onSyncCommitted: (@MainActor () -> Void)?
    private var intakePaused = false
    private var operation: Task<Connection, Never>?
    private var connecting = false

    init(authorize: @escaping @MainActor () async -> Connection,
         restore: @escaping @MainActor () async -> Connection,
         hydrate: @escaping @MainActor (ClosedRange<Date>, Calendar) async -> Bool,
         clock: (@MainActor () -> Date)? = nil,
         calendar: (@MainActor () -> Calendar)? = nil,
         sessionClock: GooseClock = .live(),
         flushWrites: @escaping @MainActor () async -> Void = {}) {
        self.authorize = authorize
        self.restore = restore
        self.hydrate = hydrate
        capture = {
            let time = sessionClock.snapshot()
            return (clock?() ?? time.instant, calendar?() ?? time.calendar)
        }
        self.flushWrites = flushWrites
    }

    convenience init(store: GooseStoreCoordinator, defaults: UserDefaults) {
        let bridge = HealthKitBridge(appleDeviceId: "apple-health", coordinator: store, defaults: defaults)
        self.init(authorize: {
            await bridge.requestAuthorization()
            return Self.connection(for: bridge.auth)
        }, restore: {
            await bridge.refreshAuthIfPreviouslyGranted()
            return Self.connection(for: bridge.auth)
        }, hydrate: { window, calendar in
            let synced = await bridge.sync(window: window, calendar: calendar)
            if synced { bridge.enableLiveDelivery() }
            return synced
        }, sessionClock: store.sessionClock, flushWrites: {
            guard await bridge.hasWriteGrant() else { return }
            _ = await bridge.writeBackAfterNewData()
        })
        bridge.onSyncCommitted = { [weak self] in self?.onSyncCommitted?() }
        pauseBridge = { bridge.intakePaused = $0 }
    }

    func setIntakePaused(_ paused: Bool) {
        intakePaused = paused
        pauseBridge?(paused)
        // A system sheet can outlive Sample and return after intake has resumed.
        if paused {
            operation?.cancel()
            operation = nil
            connecting = false
        }
    }

    func connect() async -> Connection {
        if let operation {
            let wasConnecting = connecting
            let result = await operation.value
            guard !operation.isCancelled else { return .notRequested }
            if wasConnecting { return result }
            // A foreground probe in flight cannot consume the explicit connect action.
            if let current = self.operation, current != operation { return await current.value }
        }
        return await run(authorize, connecting: true)
    }

    func foreground() async -> Connection {
        if let operation { return await operation.value }
        return await run(restore)
    }

    func scoresCommitted() {
        guard !intakePaused, GooseWriterAdmission.shared.acceptsLiveWork else { return }
        Task {
            guard !intakePaused else { return }
            await flushWrites()
        }
    }

    private func run(_ resolve: @escaping @MainActor () async -> Connection, connecting: Bool = false) async -> Connection {
        guard !intakePaused, GooseWriterAdmission.shared.acceptsLiveWork else { return .notRequested }
        let generation = GooseWriterAdmission.shared.generation
        let active = Task {
            guard !Task.isCancelled, !intakePaused, GooseWriterAdmission.shared.isCurrent(generation) else { return Connection.notRequested }
            let result = await resolve()
            guard !Task.isCancelled, !intakePaused, GooseWriterAdmission.shared.isCurrent(generation) else { return Connection.notRequested }
            if result == .ready {
                let (instant, calendar) = capture()
                if !(await hydrate(Self.readWindow(now: instant, calendar: calendar), calendar)) { return Connection.failed }
            }
            guard !Task.isCancelled, !intakePaused, GooseWriterAdmission.shared.isCurrent(generation) else { return Connection.notRequested }
            return result
        }
        operation = active
        self.connecting = connecting
        defer {
            if operation == active {
                operation = nil
                self.connecting = false
            }
        }
        return await active.value
    }

    static func connection(for auth: HealthKitBridge.AuthState) -> Connection {
        switch auth {
        case .authorized: .ready
        case .unknown: .notRequested
        case .denied: .denied
        case .entitlementMissing: .importFile
        case .unavailable: .unavailable
        case .requestFailed: .failed
        }
    }

    nonisolated static func readWindow(now: Date, calendar: Calendar, days: Int = 30) -> ClosedRange<Date> {
        let midnight = calendar.startOfDay(for: now)
        let start = calendar.date(byAdding: .day, value: 1 - min(30, max(1, days)), to: midnight) ?? midnight
        return start...now
    }
}

extension GooseHealthLink.Connection {
    var status: HealthAccess.Status {
        switch self {
        case .ready: .available
        case .notRequested: .notRequested
        case .denied: .denied
        case .importFile, .unavailable: .unprovisioned
        case .failed: .requestFailed
        }
    }
}
