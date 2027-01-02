#if os(iOS)
@preconcurrency import BackgroundTasks
import Foundation
import os

/// Best-effort periodic fallback for exporting locally-banked strap data to Apple Health.
///
/// Fresh WHOOP offloads still use the immediate completion hook in the app; this scheduler covers
/// data already in the local store when the app remains closed. `BGAppRefreshTaskRequest` does not
/// guarantee an exact cadence, so the one-hour date is deliberately only an earliest-begin request.
@MainActor
enum HealthWritebackBackgroundScheduler {
    /// The same literal as `BGTaskSchedulerPermittedIdentifiers` in `GooseiOS/Resources/Info.plist`. Fixed, not built from
    /// the bundle id: AltStore/SideStore re-sign under a rewritten bundle id, which would no longer match the plist.
    static let taskIdentifier = "io.github.creasybear.goose.healthwriteback"
    /// Only the earliest begin date; BackgroundTasks picks the real time (upstream `HealthWritebackSchedulePolicy`).
    static let refreshInterval: TimeInterval = 60 * 60

    /// Register at launch, before the first scene finishes connecting. The operation returns whether
    /// the HealthKit write completed; authorization absence is a successful no-op and cancels the next
    /// request in the app-owned closure.
    static func register(perform operation: @escaping @MainActor () async -> Bool) {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: taskIdentifier, using: nil) { task in
            let completion = TaskCompletionGuard(task: task)
            let worker = Task { @MainActor in
                // Refresh requests are single-shot. Arm the successor before doing any HealthKit work so
                // expiration cannot leave periodic export permanently unscheduled.
                await submit(now: Date())
                let succeeded = await operation()
                guard !Task.isCancelled else { return }
                completion.finish(success: succeeded)
            }
            task.expirationHandler = {
                worker.cancel()
                completion.finish(success: false)
            }
        }
    }

    /// Keep exactly one pending request. Calling this on authorization, foreground, and background
    /// transitions is therefore idempotent and also repairs a request the system discarded.
    private static var scheduleTask: Task<Void, Never>?

    static func schedule(now: Date = Date()) {
        scheduleTask?.cancel()
        scheduleTask = Task { await submit(now: now) }
    }

    private static func submit(now: Date) async {
        let status = await HealthAccess.currentStatus()
        guard !Task.isCancelled, GooseWriterAdmission.shared.acceptsLiveWork else { return }
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: taskIdentifier)
        guard status == .available else { return }
        let request = BGAppRefreshTaskRequest(identifier: taskIdentifier)
        request.earliestBeginDate = now.addingTimeInterval(refreshInterval)
        try? BGTaskScheduler.shared.submit(request)
    }

    static func cancel() {
        scheduleTask?.cancel()
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: taskIdentifier)
    }

    static func updateSchedule(isAuthorized: Bool) {
        if isAuthorized {
            schedule()
        } else {
            cancel()
        }
    }

    /// `BGTask` completion is single-shot even when normal completion races expiration.
    private final class TaskCompletionGuard: Sendable {
        private let task: BGTask
        private let finished = OSAllocatedUnfairLock(initialState: false)

        init(task: BGTask) { self.task = task }

        func finish(success: Bool) {
            let shouldComplete = finished.withLock { finished -> Bool in
                guard !finished else { return false }
                finished = true
                return true
            }
            guard shouldComplete else { return }
            task.setTaskCompleted(success: success)
            task.expirationHandler = nil
        }
    }
}
#endif
